package org.asamk.signal.manager.helper;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.asamk.signal.manager.Manager;
import org.asamk.signal.manager.api.CallInfo;
import org.asamk.signal.manager.api.GroupId;
import org.asamk.signal.manager.api.GroupNotFoundException;
import org.asamk.signal.manager.api.MessageEnvelope;
import org.asamk.signal.manager.api.NotAGroupMemberException;
import org.asamk.signal.manager.api.Pair;
import org.asamk.signal.manager.api.TurnServer;
import org.asamk.signal.manager.internal.SignalDependencies;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.storage.groups.GroupInfoV2;
import org.asamk.signal.manager.storage.recipients.RecipientId;
import org.asamk.signal.manager.util.Utils;
import org.signal.core.models.ServiceId;
import org.signal.libsignal.protocol.IdentityKey;
import org.signal.libsignal.zkgroup.groups.GroupMasterKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.signalservice.api.messages.SendMessageResult;
import org.whispersystems.signalservice.api.messages.calls.AnswerMessage;
import org.whispersystems.signalservice.api.messages.calls.BusyMessage;
import org.whispersystems.signalservice.api.messages.calls.HangupMessage;
import org.whispersystems.signalservice.api.messages.calls.IceUpdateMessage;
import org.whispersystems.signalservice.api.messages.calls.OfferMessage;
import org.whispersystems.signalservice.api.messages.calls.OpaqueMessage;
import org.whispersystems.signalservice.api.messages.calls.SignalServiceCallMessage;
import org.whispersystems.signalservice.api.push.exceptions.ProofRequiredException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.asamk.signal.manager.util.Utils.callIdUnsigned;
import static org.asamk.signal.manager.util.Utils.handleResponseException;

/**
 * Manages active voice calls: tracks state, spawns/monitors the signal-call-tunnel
 * subprocess, routes incoming call messages, and handles timeouts.
 */
public class CallManager implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(CallManager.class);
    private static final long RING_TIMEOUT_MS = 60_000;
    static final String DEFAULT_SFU_URL = "https://sfu.voip.signal.org";
    private static final ObjectMapper mapper = new ObjectMapper();

    private final Context context;
    private final SignalAccount account;
    private final SignalDependencies dependencies;
    private final Map<Long, CallState> activeCalls = new ConcurrentHashMap<>();
    private final List<Manager.CallEventListener> callEventListeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "call-timeout-scheduler");
        t.setDaemon(true);
        return t;
    });

    public CallManager(final Context context) {
        this.context = context;
        this.account = context.getAccount();
        this.dependencies = context.getDependencies();
    }

    public void addCallEventListener(Manager.CallEventListener listener) {
        callEventListeners.add(listener);
    }

    public void removeCallEventListener(Manager.CallEventListener listener) {
        callEventListeners.remove(listener);
    }

    private void fireCallEvent(CallState state, String reason) {
        var callInfo = state.toCallInfo(account.getRecipientAddressResolver());
        for (var listener : callEventListeners) {
            try {
                listener.handleCallEvent(callInfo, reason);
            } catch (Throwable e) {
                logger.warn("Call event listener failed, ignoring", e);
            }
        }
    }

    public CallInfo startOutgoingCall(
            final RecipientId recipientId
    ) throws IOException {
        var callId = generateCallId();
        var recipientAddress = account.getRecipientAddressResolver().resolveRecipientAddress(recipientId);

        var state = new CallState(callId, CallInfo.State.RINGING_OUTGOING, recipientId, null, true);
        logger.debug("Starting outgoing call {} to {} (recipientId: {})",
                callIdUnsigned(callId),
                recipientAddress,
                recipientId);
        activeCalls.put(callId, state);
        dependencies.getAuthenticatedSignalWebSocket().registerKeepAliveToken("call" + callId);
        dependencies.getUnauthenticatedSignalWebSocket().registerKeepAliveToken("call" + callId);
        fireCallEvent(state, null);

        // Spawn call tunnel binary and connect control channel
        spawnMediaTunnel(state);

        // Fetch TURN servers
        var turnServers = getTurnServers();

        // Send createOutgoingCall + proceed via control channel
        var createMsg = mapper.createObjectNode();
        createMsg.put("type", "createOutgoingCall");
        createMsg.put("callId", Utils.callIdUnsigned(callId));
        createMsg.put("peerId", recipientAddress.toString());
        sendControlMessage(state, writeJson(createMsg));
        sendProceed(state, callId, turnServers);

        // Schedule ring timeout
        scheduler.schedule(() -> handleRingTimeout(callId), RING_TIMEOUT_MS, TimeUnit.MILLISECONDS);

        logger.debug("Started outgoing call {} to {}", callIdUnsigned(callId), recipientAddress);
        return state.toCallInfo(account.getRecipientAddressResolver());
    }

    public CallInfo startGroupCall(
            final GroupId groupId,
            final boolean ring
    ) throws IOException, GroupNotFoundException, NotAGroupMemberException {
        final var group = context.getGroupHelper().getGroup(groupId);
        if (group == null) {
            throw new GroupNotFoundException(groupId);
        }
        if (!(group instanceof GroupInfoV2 groupInfoV2)) {
            throw new IOException("Group calls are only supported for Signal group v2 groups.");
        }
        if (!groupInfoV2.isMember(account.getSelfRecipientId())) {
            throw new NotAGroupMemberException(groupId, groupInfoV2.getTitle());
        }
        final var selfAci = account.getAci();
        if (selfAci == null) {
            throw new IOException("Cannot start group call without a local ACI.");
        }

        final var callId = generateCallId();
        final var state = new CallState(callId,
                CallInfo.State.CONNECTING,
                null,
                null,
                true,
                groupId,
                groupInfoV2.getMasterKey());
        state.ringOnJoin = ring;
        logger.debug("Starting group call {} for group {}", callIdUnsigned(callId), groupId.toBase64());

        activeCalls.put(callId, state);
        dependencies.getAuthenticatedSignalWebSocket().registerKeepAliveToken("call" + callId);
        dependencies.getUnauthenticatedSignalWebSocket().registerKeepAliveToken("call" + callId);
        fireCallEvent(state, null);

        spawnMediaTunnel(state);

        final var selfUuidBytes = GroupV2Helper.uuidToBytes(selfAci.getRawUuid());
        final var members = context.getGroupV2Helper().getGroupCallMembers(groupInfoV2);
        sendControlMessage(state, buildJoinGroupMessage(groupId.serialize(), DEFAULT_SFU_URL, selfUuidBytes, members));

        return state.toCallInfo(account.getRecipientAddressResolver());
    }

    public void ringGroupCall(final long callId, final RecipientId recipientId) throws IOException {
        final var state = getActiveCall(callId);
        if (state.groupId == null) {
            throw new IOException("Call " + callIdUnsigned(callId) + " is not a group call");
        }
        byte[] recipientUuidBytes = null;
        if (recipientId != null) {
            final var address = context.getRecipientHelper().resolveSignalServiceAddress(recipientId);
            recipientUuidBytes = GroupV2Helper.uuidToBytes(address.getServiceId().getRawUuid());
        }
        sendControlMessage(state, buildRingMessage(recipientUuidBytes));
    }

    public void leaveGroupCall(final long callId) throws IOException {
        final var state = getActiveCall(callId);
        if (state.groupId == null) {
            throw new IOException("Call " + callIdUnsigned(callId) + " is not a group call");
        }
        endCall(callId, "local_hangup");
    }

    public boolean hasActiveGroupCall() {
        return activeCalls.values().stream().anyMatch(s -> s.groupId != null);
    }

    public void handleIncomingOpaqueCallMessage(
            final RecipientId sender,
            final int deviceId,
            final byte[] opaque,
            final long timestampMs
    ) {
        if (opaque == null || !hasActiveGroupCall()) {
            return;
        }
        final var address = context.getRecipientHelper().resolveSignalServiceAddress(sender);
        final var senderUuidBytes = GroupV2Helper.uuidToBytes(address.getServiceId().getRawUuid());
        final var ageMs = Math.max(0L, System.currentTimeMillis() - timestampMs);
        final var msg = buildReceivedCallMessage(senderUuidBytes, deviceId, opaque, ageMs);
        for (final var state : activeCalls.values()) {
            if (state.groupId != null) {
                sendControlMessage(state, msg);
            }
        }
    }

    public CallInfo acceptIncomingCall(final long callId) throws IOException {
        final var state = getActiveCall(callId);
        if (state.state != CallInfo.State.RINGING_INCOMING) {
            throw new IOException("Call "
                    + callId
                    + " is not in RINGING_INCOMING state (current: "
                    + state.state
                    + ")");
        }

        // Defer the accept until the tunnel reports Ringing state.
        // Sending accept too early (while RingRTC is in ConnectingBeforeAccepted)
        // causes it to be silently dropped.
        state.acceptPending = true;
        // If the tunnel is already in Ringing state, send immediately
        sendAcceptIfReady(state);

        state.state = CallInfo.State.CONNECTING;
        fireCallEvent(state, null);

        logger.debug("Accepted incoming call {}", callIdUnsigned(callId));
        return state.toCallInfo(account.getRecipientAddressResolver());
    }

    public void hangupCall(final long callId) throws IOException {
        getActiveCall(callId);
        endCall(callId, "local_hangup");
    }

    public SendMessageResult rejectCall(final long callId) throws IOException {
        final var callState = getActiveCall(callId);

        final var result = sendBusyMessage(callState.callId, callState.recipientId, callState.deviceId);

        endCall(callId, "rejected");
        return result;
    }

    public List<CallInfo> listActiveCalls() {
        return activeCalls.values()
                .stream()
                .map((CallState callState) -> callState.toCallInfo(account.getRecipientAddressResolver()))
                .toList();
    }

    public List<TurnServer> getTurnServers() throws IOException {
        try {
            var turnServerList = handleResponseException(dependencies.getCallingApi().getTurnServerInfo());
            return turnServerList.stream()
                    .map(info -> new TurnServer(info.getUsername(), info.getPassword(), info.getUrls()))
                    .toList();
        } catch (Throwable e) {
            logger.warn("Failed to get TURN server info, returning empty list", e);
            return List.of();
        }
    }

    // --- Incoming call message handling ---

    public void handleIncomingOffer(
            final RecipientId recipientId,
            final int deviceId,
            final long callId,
            final MessageEnvelope.Call.Offer.Type type,
            final byte[] opaque
    ) {
        if (callEventListeners.isEmpty()) {
            logger.debug("Ignoring incoming offer for call {}: no call event listeners registered",
                    callIdUnsigned(callId));
            return;
        }

        var senderAddress = account.getRecipientAddressResolver()
                .resolveRecipientAddress(recipientId)
                .toApiRecipientAddress();

        logger.debug("Incoming offer opaque ({} bytes)", opaque == null ? 0 : opaque.length);

        var state = new CallState(callId, CallInfo.State.RINGING_INCOMING, recipientId, deviceId, false);
        logger.debug("Starting incoming call {} from {} (recipientId: {})",
                callIdUnsigned(callId),
                senderAddress,
                recipientId);
        activeCalls.put(callId, state);

        // Spawn call tunnel binary immediately
        spawnMediaTunnel(state);

        // Get identity keys for the receivedOffer message
        // Use raw 32-byte Curve25519 public key (without 0x05 DJB prefix) to match Signal Android
        byte[] localIdentityKey = getRawIdentityKeyBytes(account.getAciIdentityKeyPair().getPublicKey());
        byte[] remoteIdentityKey = getRemoteIdentityKey(state);

        // Fetch TURN servers
        List<TurnServer> turnServers;
        try {
            turnServers = getTurnServers();
        } catch (IOException e) {
            logger.warn("Failed to get TURN servers for incoming call {}", callIdUnsigned(callId), e);
            turnServers = List.of();
        }

        // Send receivedOffer to subprocess
        var offerMsg = mapper.createObjectNode();
        offerMsg.put("type", "receivedOffer");
        offerMsg.put("callId", Utils.callIdUnsigned(callId));
        offerMsg.put("peerId", senderAddress.toString());
        offerMsg.put("senderDeviceId", deviceId);
        offerMsg.put("opaque", java.util.Base64.getEncoder().encodeToString(opaque));
        offerMsg.put("age", 0);
        offerMsg.put("senderIdentityKey", java.util.Base64.getEncoder().encodeToString(remoteIdentityKey));
        offerMsg.put("receiverIdentityKey", java.util.Base64.getEncoder().encodeToString(localIdentityKey));
        sendControlMessage(state, writeJson(offerMsg));

        // Send proceed with TURN servers
        sendProceed(state, callId, turnServers);

        fireCallEvent(state, null);

        // Schedule ring timeout
        scheduler.schedule(() -> handleRingTimeout(callId), RING_TIMEOUT_MS, TimeUnit.MILLISECONDS);

        logger.debug("Incoming call {} from {}", callIdUnsigned(callId), senderAddress);
    }

    public void handleIncomingAnswer(final long callId, final int deviceId, final byte[] opaque) {
        var state = activeCalls.get(callId);
        if (state == null) {
            logger.warn("Received answer for unknown call {}", callIdUnsigned(callId));
            return;
        }

        // Get identity keys
        // Use raw 32-byte Curve25519 public key (without 0x05 DJB prefix) to match Signal Android
        byte[] localIdentityKey = getRawIdentityKeyBytes(account.getAciIdentityKeyPair().getPublicKey());
        byte[] remoteIdentityKey = getRemoteIdentityKey(state);

        // Forward raw opaque to subprocess
        var answerMsg = mapper.createObjectNode();
        answerMsg.put("type", "receivedAnswer");
        answerMsg.put("opaque", java.util.Base64.getEncoder().encodeToString(opaque));
        answerMsg.put("senderDeviceId", deviceId);
        answerMsg.put("senderIdentityKey", java.util.Base64.getEncoder().encodeToString(remoteIdentityKey));
        answerMsg.put("receiverIdentityKey", java.util.Base64.getEncoder().encodeToString(localIdentityKey));
        sendControlMessage(state, writeJson(answerMsg));

        state.deviceId = deviceId;
        state.state = CallInfo.State.CONNECTING;
        fireCallEvent(state, null);

        logger.debug("Received answer for call {}", callIdUnsigned(callId));
    }

    public void handleIncomingIceCandidate(final long callId, final byte[] opaque, final int deviceId) {
        var state = activeCalls.get(callId);
        if (state == null) {
            logger.debug("Received ICE candidate for unknown call {}", callIdUnsigned(callId));
            return;
        }

        // Forward to subprocess as receivedIce
        var iceMsg = mapper.createObjectNode();
        iceMsg.put("type", "receivedIce");
        iceMsg.put("senderDeviceId", deviceId);
        var candidates = iceMsg.putArray("candidates");
        candidates.add(java.util.Base64.getEncoder().encodeToString(opaque));
        sendControlMessage(state, writeJson(iceMsg));
        logger.debug("Forwarded ICE candidate to tunnel for call {}", callIdUnsigned(callId));
    }

    public void handleIncomingHangup(final long callId) {
        if (callEventListeners.isEmpty() && !activeCalls.containsKey(callId)) {
            return;
        }
        endCall(callId, "remote_hangup");
    }

    public void handleIncomingBusy(final long callId) {
        if (callEventListeners.isEmpty() && !activeCalls.containsKey(callId)) {
            return;
        }
        endCall(callId, "remote_busy");
    }

    // --- Internal helpers ---

    private CallState getActiveCall(final long callId) throws IOException {
        var state = activeCalls.get(callId);
        if (state == null) {
            throw new IOException("No active call with id " + callIdUnsigned(callId));
        }
        return state;
    }

    private SendMessageResult sendBusyMessage(final long callId, final RecipientId recipientId, final int deviceId) {
        var busyMessage = new BusyMessage(callId);
        var callMessage = SignalServiceCallMessage.forBusy(busyMessage, deviceId);
        return context.getSendHelper().sendCallMessage(callMessage, recipientId);
    }

    private void sendControlMessage(CallState state, String json) {
        if (state.controlWriter == null) {
            logger.debug("Queueing control message for call {} (not yet connected): {}",
                    callIdUnsigned(state.callId),
                    json);
            state.pendingControlMessages.add(json);
            return;
        }
        state.controlWriter.println(json);
    }

    private void sendProceed(CallState state, long callId, List<TurnServer> turnServers) {
        var proceedMsg = mapper.createObjectNode();
        proceedMsg.put("type", "proceed");
        proceedMsg.put("callId", Utils.callIdUnsigned(callId));
        proceedMsg.put("hideIp", false);
        var iceServers = proceedMsg.putArray("iceServers");
        for (var ts : turnServers) {
            var server = iceServers.addObject();
            server.put("username", ts.username());
            server.put("password", ts.password());
            var urls = server.putArray("urls");
            for (var url : ts.urls()) {
                urls.add(url);
            }
        }
        sendControlMessage(state, writeJson(proceedMsg));
    }

    private void spawnMediaTunnel(CallState state) {
        try {
            var command = new ArrayList<>(List.of(findTunnelBinary()));

            var processBuilder = new ProcessBuilder(command);
            // Keep stdout and stderr separate: stdout = control protocol, stderr = logging
            processBuilder.redirectErrorStream(false);
            var process = processBuilder.start();

            state.tunnelProcess = process;

            // Write config JSON to stdin, then keep stdin open for control messages
            var config = buildConfig(state);
            var stdinStream = process.getOutputStream();
            stdinStream.write(config.getBytes(StandardCharsets.UTF_8));
            stdinStream.write('\n');
            stdinStream.flush();

            // stdin is the control write channel
            state.controlWriter = new PrintWriter(new OutputStreamWriter(stdinStream, StandardCharsets.UTF_8), true);

            // Flush any pending control messages
            for (var msg : state.pendingControlMessages) {
                state.controlWriter.println(msg);
            }
            state.pendingControlMessages.clear();

            // If accept was deferred, send it now
            sendAcceptIfReady(state);

            // Read control events from subprocess stdout
            Thread.ofVirtual()
                    .name("control-read-" + callIdUnsigned(state.callId))
                    .start(() -> readControlEvents(state, process.getInputStream()));

            // Drain subprocess stderr to prevent pipe buffer deadlock
            Thread.ofVirtual().name("tunnel-stderr-" + callIdUnsigned(state.callId)).start(() -> {
                try (var reader = new BufferedReader(new InputStreamReader(process.getErrorStream(),
                        StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        logger.debug("[tunnel-{}] {}", callIdUnsigned(state.callId), line);
                    }
                } catch (IOException ignored) {
                }
            });

            // Monitor process exit
            process.onExit().thenAcceptAsync(p -> {
                logger.debug("Tunnel for call {} exited with code {}", callIdUnsigned(state.callId), p.exitValue());
                if (activeCalls.containsKey(state.callId)) {
                    endCall(state.callId, "tunnel_exit");
                }
            });

            logger.debug("Spawned signal-call-tunnel for call {}", callIdUnsigned(state.callId));
        } catch (Exception e) {
            logger.error("Failed to spawn tunnel for call {}", callIdUnsigned(state.callId), e);
            endCall(state.callId, "tunnel_spawn_error");
        }
    }

    private String findTunnelBinary() {
        // Check environment variable first
        var envPath = System.getenv("SIGNAL_CALL_TUNNEL_BIN");
        if (envPath != null && !envPath.isEmpty()) {
            return envPath;
        }

        // Check relative to the signal-cli installation directory
        try {
            var codeSource = CallManager.class.getProtectionDomain().getCodeSource();
            if (codeSource != null) {
                var jarPath = Path.of(codeSource.getLocation().toURI());
                var binPath = tunnelBinaryFromCodeSourcePath(jarPath);
                if (Files.isExecutable(binPath)) {
                    return binPath.toString();
                }
            }
        } catch (Exception e) {
            logger.debug("Failed to determine install dir from code source", e);
        }

        // Fall back to PATH
        return "signal-call-tunnel";
    }

    /**
     * Resolves the expected tunnel binary path from a code source path.
     * The code source (jar or class dir) is expected to be in {@code <install>/lib/},
     * so we go up two levels to reach the install root, then look for
     * {@code bin/signal-call-tunnel}.
     */
    static Path tunnelBinaryFromCodeSourcePath(Path codeSourcePath) {
        var installDir = codeSourcePath.getParent().getParent();
        return installDir.resolve("bin").resolve("signal-call-tunnel");
    }

    private String buildConfig(CallState state) {
        return buildConfig(state, account.getDeviceId());
    }

    static String buildConfig(CallState state, int localDeviceId) {
        var config = mapper.createObjectNode();
        config.put("call_id", Utils.callIdUnsigned(state.callId));
        config.put("is_outgoing", state.isOutgoing);
        config.put("local_device_id", localDeviceId);
        return writeJson(config);
    }

    private void readControlEvents(CallState state, java.io.InputStream inputStream) {
        try (var reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                logger.debug("Control event for call {}: {}", callIdUnsigned(state.callId), line);

                try {
                    var json = mapper.readTree(line);
                    var type = json.has("type") ? json.get("type").asText() : "";

                    switch (type) {
                        case "ready" -> {
                            if (json.has("inputDeviceName")) {
                                state.inputDeviceName = json.get("inputDeviceName").asText();
                            }
                            if (json.has("outputDeviceName")) {
                                state.outputDeviceName = json.get("outputDeviceName").asText();
                            }
                            logger.debug("Tunnel ready for call {}: input={}, output={}",
                                    callIdUnsigned(state.callId),
                                    state.inputDeviceName,
                                    state.outputDeviceName);
                        }
                        case "sendOffer" -> {
                            var opaqueB64 = json.get("opaque").asText();
                            var opaque = java.util.Base64.getDecoder().decode(opaqueB64);
                            logSendMessageResult(sendOfferViaSignal(state, opaque));
                        }
                        case "sendAnswer" -> {
                            var opaqueB64 = json.get("opaque").asText();
                            var opaque = java.util.Base64.getDecoder().decode(opaqueB64);
                            logSendMessageResult(sendAnswerViaSignal(state, opaque));
                        }
                        case "sendIce" -> {
                            var candidatesArr = json.get("candidates");
                            var opaqueList = new ArrayList<byte[]>();
                            for (var c : candidatesArr) {
                                opaqueList.add(java.util.Base64.getDecoder().decode(c.get("opaque").asText()));
                            }
                            logSendMessageResult(sendIceViaSignal(state, opaqueList));
                        }
                        case "sendHangup" -> {
                            // RingRTC wants us to send a hangup message via Signal protocol.
                            // This is NOT a local state change — local state is handled by stateChange events.
                            var hangupType = json.has("hangupType")
                                    ? json.get("hangupType").asText("normal")
                                    : "normal";
                            // Skip multi-device hangup types — signal-cli is single-device,
                            // and sending these to the remote peer causes it to terminate the call.
                            if (hangupType.contains("onanotherdevice")) {
                                logger.debug("Ignoring multi-device hangup type: {}", hangupType);
                            } else {
                                logSendMessageResult(sendHangupViaSignal(state, hangupType));
                            }
                        }
                        case "sendBusy" -> {
                            logSendMessageResult(sendBusyViaSignal(state));
                        }
                        case "stateChange" -> {
                            var ringrtcState = json.get("state").asText();
                            var reason = json.has("reason") ? json.get("reason").asText(null) : null;
                            handleStateChange(state, ringrtcState, reason);
                        }
                        case "request" -> {
                            var what = json.path("what").asText("");
                            handleGroupRequest(state, what);
                        }
                        case "sendCallMessage" -> {
                            var recipientUuid = Base64.getDecoder().decode(json.get("recipientUuid").asText());
                            var opaque = Base64.getDecoder().decode(json.get("opaque").asText());
                            var urgent = json.path("urgent").asBoolean(false);
                            sendOpaqueToRecipient(recipientUuid, opaque, urgent);
                        }
                        case "sendCallMessageToGroup" -> {
                            var groupIdBytes = Base64.getDecoder().decode(json.get("groupId").asText());
                            var opaque = Base64.getDecoder().decode(json.get("opaque").asText());
                            var urgent = json.path("urgent").asBoolean(false);
                            var recipientUuids = new ArrayList<byte[]>();
                            if (json.has("recipientUuids") && json.get("recipientUuids").isArray()) {
                                for (var u : json.get("recipientUuids")) {
                                    recipientUuids.add(Base64.getDecoder().decode(u.asText()));
                                }
                            }
                            sendOpaqueToGroup(state, groupIdBytes, opaque, urgent, recipientUuids);
                        }
                        case "groupState" -> {
                            var groupState = json.path("state").asText("");
                            if (json.hasNonNull("eraId")) {
                                state.groupEraId = json.get("eraId").asText();
                            }
                            handleGroupStateChange(state, groupState);
                        }
                        case "groupParticipants" -> handleGroupParticipantsUpdate(state, json, line);
                        case "groupRing" -> logger.debug("Group ring update for call {}: {}",
                                callIdUnsigned(state.callId),
                                line);
                        case "error" -> {
                            var message = json.has("message") ? json.get("message").asText("unknown") : "unknown";
                            logger.error("Tunnel error for call {}: {}", callIdUnsigned(state.callId), message);
                            endCall(state.callId, "tunnel_error");
                        }
                        default -> {
                            logger.debug("Unknown control event type '{}' for call {}",
                                    type,
                                    callIdUnsigned(state.callId));
                        }
                    }
                } catch (Exception e) {
                    logger.warn("Failed to parse control event JSON for call {}: {}",
                            callIdUnsigned(state.callId),
                            e.getMessage());
                }
            }
        } catch (IOException e) {
            logger.debug("Control read ended for call {}: {}", callIdUnsigned(state.callId), e.getMessage());
        }
    }

    private void handleStateChange(CallState state, String ringrtcState, String reason) {
        if (ringrtcState.startsWith("Incoming")) {
            // Don't downgrade if we've already accepted
            if (state.state == CallInfo.State.CONNECTING) return;
            state.state = CallInfo.State.RINGING_INCOMING;
        } else if (ringrtcState.startsWith("Outgoing")) {
            state.state = CallInfo.State.RINGING_OUTGOING;
        } else if ("Ringing".equals(ringrtcState)) {
            // Tunnel is now ready to accept — flush deferred accept if pending
            state.tunnelRinging = true;
            sendAcceptIfReady(state);
            return;
        } else if ("Connected".equals(ringrtcState)) {
            state.state = CallInfo.State.CONNECTED;
        } else if ("Connecting".equals(ringrtcState)) {
            state.state = CallInfo.State.RECONNECTING;
        } else if ("Ended".equals(ringrtcState) || "Rejected".equals(ringrtcState)) {
            endCall(state.callId, reason != null ? reason : ringrtcState.toLowerCase());
            return;
        } else if ("Concluded".equals(ringrtcState)) {
            // Cleanup, no-op
            return;
        }
        fireCallEvent(state, reason);
    }

    public static void logSendMessageResult(SendMessageResult result) {
        var identifier = result.getAddress().getIdentifier();
        if (result.getProofRequiredFailure() != null) {
            final var failure = result.getProofRequiredFailure();
            logger.warn(
                    "CAPTCHA proof required for sending to \"{}\", available options \"{}\" with challenge token \"{}\", or wait \"{}\" seconds.\n",
                    identifier,
                    failure.getOptions()
                            .stream()
                            .map(ProofRequiredException.Option::toString)
                            .collect(Collectors.joining(", ")),
                    failure.getToken(),
                    failure.getRetryAfterSeconds());
        } else if (result.isNetworkFailure()) {
            logger.warn("Network failure for \"{}\"", identifier);
        } else if (result.getRateLimitFailure() != null) {
            logger.warn("Rate limit failure for \"{}\"", identifier);
        } else if (result.isUnregisteredFailure()) {
            logger.warn("Unregistered user \"{}\"", identifier);
        } else if (result.getIdentityFailure() != null) {
            logger.warn("Untrusted Identity for \"{}\"", identifier);
        }
    }

    private void sendAcceptIfReady(CallState state) {
        if (state.acceptPending && state.tunnelRinging && state.controlWriter != null) {
            state.acceptPending = false;
            logger.debug("Sending deferred accept for call {}", callIdUnsigned(state.callId));
            var acceptMsg = mapper.createObjectNode();
            acceptMsg.put("type", "accept");
            state.controlWriter.println(writeJson(acceptMsg));
        }
    }

    private SendMessageResult sendOfferViaSignal(CallState state, byte[] opaque) {
        var offerMessage = new OfferMessage(state.callId, OfferMessage.Type.AUDIO_CALL, opaque);
        var callMessage = SignalServiceCallMessage.forOffer(offerMessage, state.deviceId);
        final var result = context.getSendHelper().sendCallMessage(callMessage, state.recipientId);
        logger.debug("Sent offer via Signal for call {}", callIdUnsigned(state.callId));
        return result;
    }

    private SendMessageResult sendAnswerViaSignal(CallState state, byte[] opaque) {
        var answerMessage = new AnswerMessage(state.callId, opaque);
        var callMessage = SignalServiceCallMessage.forAnswer(answerMessage, state.deviceId);
        final var result = context.getSendHelper().sendCallMessage(callMessage, state.recipientId);
        logger.debug("Sent answer via Signal for call {}", callIdUnsigned(state.callId));
        return result;
    }

    private SendMessageResult sendIceViaSignal(CallState state, List<byte[]> opaqueList) {
        var iceUpdates = opaqueList.stream().map(opaque -> new IceUpdateMessage(state.callId, opaque)).toList();
        var callMessage = SignalServiceCallMessage.forIceUpdates(iceUpdates, state.deviceId);
        final var result = context.getSendHelper().sendCallMessage(callMessage, state.recipientId);
        logger.debug("Sent {} ICE candidates via Signal for call {}", opaqueList.size(), callIdUnsigned(state.callId));
        return result;
    }

    private SendMessageResult sendBusyViaSignal(CallState state) {
        var busyMessage = new BusyMessage(state.callId);
        var callMessage = SignalServiceCallMessage.forBusy(busyMessage, state.deviceId);
        return context.getSendHelper().sendCallMessage(callMessage, state.recipientId);
    }

    private SendMessageResult sendHangupViaSignal(CallState state, String hangupType) {
        var type = switch (hangupType) {
            case "accepted", "acceptedonanotherdevice" -> HangupMessage.Type.ACCEPTED;
            case "declined", "declinedonanotherdevice" -> HangupMessage.Type.DECLINED;
            case "busy", "busyonanotherdevice" -> HangupMessage.Type.BUSY;
            default -> HangupMessage.Type.NORMAL;
        };
        var hangupMessage = new HangupMessage(state.callId, type, 0);
        var callMessage = SignalServiceCallMessage.forHangup(hangupMessage, state.deviceId);
        final var result = context.getSendHelper().sendCallMessage(callMessage, state.recipientId);
        logger.debug("Sent hangup ({}) via Signal for call {}", hangupType, callIdUnsigned(state.callId));
        return result;
    }

    private byte[] getRemoteIdentityKey(CallState state) {
        try {
            var address = context.getRecipientHelper().resolveSignalServiceAddress(state.recipientId);
            var serviceId = address.getServiceId();
            var identityInfo = account.getIdentityKeyStore().getIdentityInfo(serviceId);
            if (identityInfo != null) {
                return getRawIdentityKeyBytes(identityInfo.getIdentityKey());
            }
        } catch (Exception e) {
            logger.warn("Failed to get remote identity key for call {}", callIdUnsigned(state.callId), e);
        }
        logger.warn("Using local identity key as fallback for remote identity key");
        return getRawIdentityKeyBytes(account.getAciIdentityKeyPair().getPublicKey());
    }

    /**
     * Strip the 0x05 DJB type prefix from a serialized identity key to get the
     * raw 32-byte Curve25519 public key. Signal Android does this via
     * WebRtcUtil.getPublicKeyBytes() before passing keys to RingRTC.
     */
    private static byte[] getRawIdentityKeyBytes(IdentityKey identityKey) {
        var serializedKey = identityKey.serialize();
        return getRawIdentityKeyBytes(serializedKey);
    }

    private static byte[] getRawIdentityKeyBytes(final byte[] serializedKey) {
        if (serializedKey.length == 33 && serializedKey[0] == 0x05) {
            return java.util.Arrays.copyOfRange(serializedKey, 1, serializedKey.length);
        }
        return serializedKey;
    }

    private void handleGroupRequest(final CallState state, final String what) {
        if (state.groupId == null || state.groupMasterKey == null) {
            logger.warn("Ignoring group request '{}' for non-group call {}", what, callIdUnsigned(state.callId));
            return;
        }
        Thread.ofVirtual().name("group-req-" + what + "-" + callIdUnsigned(state.callId)).start(() -> {
            switch (what) {
                case "membershipProof" -> {
                    if (!state.membershipProofInFlight.compareAndSet(false, true)) {
                        logger.debug("Skipping duplicate membershipProof request for call {}",
                                callIdUnsigned(state.callId));
                        return;
                    }
                    try {
                        final var token = context.getGroupV2Helper()
                                .getExternalGroupCredentialToken(state.groupMasterKey);
                        sendControlMessage(state, buildMembershipProofMessage(token));
                    } catch (Exception e) {
                        state.membershipProofInFlight.set(false);
                        logger.error("Failed to fetch group membership proof for call {}",
                                callIdUnsigned(state.callId),
                                e);
                        endCall(state.callId, "membership_proof_error");
                    }
                }
                case "groupMembers" -> {
                    try {
                        final var group = context.getGroupHelper().getGroup(state.groupId);
                        if (group instanceof GroupInfoV2 groupInfoV2) {
                            final var members = context.getGroupV2Helper().getGroupCallMembers(groupInfoV2);
                            sendControlMessage(state, buildGroupMembersMessage(members));
                        } else {
                            logger.warn("Group {} is no longer a V2 group for call {}",
                                    state.groupId.toBase64(),
                                    callIdUnsigned(state.callId));
                        }
                    } catch (Exception e) {
                        logger.warn("Failed to refresh group members for call {}", callIdUnsigned(state.callId), e);
                    }
                }
                default -> logger.debug("Unknown group request '{}' for call {}", what, callIdUnsigned(state.callId));
            }
        });
    }

    private void handleGroupParticipantsUpdate(
            final CallState state,
            final com.fasterxml.jackson.databind.JsonNode json,
            final String rawLine
    ) {
        logger.debug("Group participants update for call {}: {}", callIdUnsigned(state.callId), rawLine);
        final var participants = new ArrayList<String>();
        final var peopleNode = json.get("people");
        if (peopleNode != null && peopleNode.isArray()) {
            for (final var person : peopleNode) {
                if (person != null && person.isTextual()) {
                    participants.add(person.asText());
                }
            }
        }
        final var speaker = json.hasNonNull("speaker") ? json.get("speaker").asText(null) : null;
        final var camera = json.hasNonNull("camera") ? json.get("camera").asText(null) : null;
        state.groupParticipants = List.copyOf(participants);
        state.groupSpeaker = speaker;
        state.groupCamera = camera;
        fireCallEvent(state, "group_participants");
    }

    private void handleGroupStateChange(final CallState state, final String groupState) {
        switch (groupState) {
            case "Joined" -> {
                state.state = CallInfo.State.CONNECTED;
                fireCallEvent(state, null);
                if (state.ringOnJoin) {
                    state.ringOnJoin = false;
                    logger.debug("Joined group call {}, ringing group members", callIdUnsigned(state.callId));
                    sendControlMessage(state, buildRingMessage(null));
                }
            }
            case "Joining" -> {
                state.state = CallInfo.State.CONNECTING;
                fireCallEvent(state, null);
            }
            case "NotJoined" -> {
                if (state.state == CallInfo.State.CONNECTED || state.state == CallInfo.State.RECONNECTING) {
                    endCall(state.callId, "group_left");
                }
            }
            default -> logger.debug("Ignoring groupState '{}' for call {}", groupState, callIdUnsigned(state.callId));
        }
    }

    private void sendOpaqueToRecipient(final byte[] recipientUuidBytes, final byte[] opaque, final boolean urgent) {
        final var uuid = bytesToUuid(recipientUuidBytes);
        final var recipientId = account.getRecipientResolver().resolveRecipient(ServiceId.ACI.from(uuid));
        final var urgency = urgent ? OpaqueMessage.Urgency.HANDLE_IMMEDIATELY : OpaqueMessage.Urgency.DROPPABLE;
        final var callMessage = SignalServiceCallMessage.forOpaque(new OpaqueMessage(opaque, urgency), null);
        logSendMessageResult(context.getSendHelper().sendCallMessage(callMessage, recipientId));
    }

    private void sendOpaqueToGroup(
            final CallState state,
            final byte[] groupIdBytes,
            final byte[] opaque,
            final boolean urgent,
            final List<byte[]> recipientUuids
    ) {
        if (state.groupId == null) {
            return;
        }
        final var selfRecipientId = account.getSelfRecipientId();
        final var targets = new LinkedHashSet<RecipientId>();
        if (!recipientUuids.isEmpty()) {
            for (var uuidBytes : recipientUuids) {
                final var uuid = bytesToUuid(uuidBytes);
                final var recipientId = account.getRecipientResolver().resolveRecipient(ServiceId.ACI.from(uuid));
                if (!recipientId.equals(selfRecipientId)) {
                    targets.add(recipientId);
                }
            }
        } else {
            final var group = context.getGroupHelper().getGroup(state.groupId);
            if (group != null) {
                targets.addAll(group.getMembersWithout(selfRecipientId));
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        final var urgency = urgent ? OpaqueMessage.Urgency.HANDLE_IMMEDIATELY : OpaqueMessage.Urgency.DROPPABLE;
        final var opaqueMessage = new OpaqueMessage(opaque, urgency);
        final var callMessage = SignalServiceCallMessage.forOutgoingGroupOpaque(groupIdBytes,
                System.currentTimeMillis(),
                opaqueMessage,
                null);
        for (var result : context.getSendHelper().sendGroupCallMessage(callMessage, targets)) {
            logSendMessageResult(result);
        }
    }

    static String buildJoinGroupMessage(
            final byte[] groupId,
            final String sfuUrl,
            final byte[] selfUuid,
            final List<Pair<byte[], byte[]>> members
    ) {
        final var node = mapper.createObjectNode();
        node.put("type", "joinGroup");
        node.put("groupId", Base64.getEncoder().encodeToString(groupId));
        node.put("sfuUrl", sfuUrl);
        if (selfUuid != null) {
            node.put("selfUuid", Base64.getEncoder().encodeToString(selfUuid));
        }
        final var membersArr = node.putArray("members");
        for (var member : members) {
            var entry = membersArr.addObject();
            entry.put("uuid", Base64.getEncoder().encodeToString(member.first()));
            entry.put("memberId", Base64.getEncoder().encodeToString(member.second()));
        }
        return writeJson(node);
    }

    static String buildRingMessage(final byte[] recipientUuid) {
        final var node = mapper.createObjectNode();
        node.put("type", "ring");
        if (recipientUuid != null) {
            node.put("recipientUuid", Base64.getEncoder().encodeToString(recipientUuid));
        }
        return writeJson(node);
    }

    static String buildMembershipProofMessage(final byte[] proof) {
        final var node = mapper.createObjectNode();
        node.put("type", "membershipProof");
        node.put("proof", Base64.getEncoder().encodeToString(proof));
        return writeJson(node);
    }

    static String buildGroupMembersMessage(final List<Pair<byte[], byte[]>> members) {
        final var node = mapper.createObjectNode();
        node.put("type", "groupMembers");
        final var membersArr = node.putArray("members");
        for (var member : members) {
            var entry = membersArr.addObject();
            entry.put("uuid", Base64.getEncoder().encodeToString(member.first()));
            entry.put("memberId", Base64.getEncoder().encodeToString(member.second()));
        }
        return writeJson(node);
    }

    static String buildReceivedCallMessage(
            final byte[] senderUuid,
            final int senderDeviceId,
            final byte[] opaque,
            final long ageMs
    ) {
        final var node = mapper.createObjectNode();
        node.put("type", "receivedCallMessage");
        node.put("senderUuid", Base64.getEncoder().encodeToString(senderUuid));
        node.put("senderDeviceId", senderDeviceId);
        node.put("opaque", Base64.getEncoder().encodeToString(opaque));
        node.put("age", ageMs);
        return writeJson(node);
    }

    static UUID bytesToUuid(final byte[] bytes) {
        final var buf = ByteBuffer.wrap(bytes);
        return new UUID(buf.getLong(), buf.getLong());
    }

    private static String writeJson(ObjectNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new RuntimeException("Failed to serialize JSON", e);
        }
    }

    private void endCall(final long callId, final String reason) {
        var state = activeCalls.remove(callId);
        dependencies.getAuthenticatedSignalWebSocket().removeKeepAliveToken("call" + callId);
        dependencies.getUnauthenticatedSignalWebSocket().removeKeepAliveToken("call" + callId);
        if (state == null) return;

        state.state = CallInfo.State.ENDED;
        fireCallEvent(state, reason);
        logger.debug("Call {} ended: {}", callIdUnsigned(callId), reason);

        // Send Signal protocol hangup to remote peer (unless this is a group call
        // or the remote side initiated the end)
        if (state.groupId == null
                && !"remote_hangup".equals(reason)
                && !"rejected".equals(reason)
                && !"remote_busy".equals(reason)
                && !"ringrtc_hangup".equals(reason)) {
            var hangupMessage = new HangupMessage(callId, HangupMessage.Type.NORMAL, 0);
            var callMessage = SignalServiceCallMessage.forHangup(hangupMessage, null);
            final var result = context.getSendHelper().sendCallMessage(callMessage, state.recipientId);
            if (!result.isSuccess()) {
                logger.warn("Failed to send hangup to remote for call {}", callIdUnsigned(callId));
                logSendMessageResult(result);
            }
        }

        // Send hangup or leaveGroup via control channel (stdin) before killing process
        if (state.controlWriter != null) {
            try {
                var endMsg = mapper.createObjectNode();
                endMsg.put("type", state.groupId != null ? "leaveGroup" : "hangup");
                state.controlWriter.println(writeJson(endMsg));
                state.controlWriter.close();
            } catch (Exception e) {
                logger.debug("Failed to send end command via control channel", e);
            }
        }

        // Kill tunnel process
        if (state.tunnelProcess != null && state.tunnelProcess.isAlive()) {
            state.tunnelProcess.destroy();
        }
    }

    private void handleRingTimeout(final long callId) {
        var state = activeCalls.get(callId);
        if (state == null) return;

        if (state.state == CallInfo.State.RINGING_INCOMING || state.state == CallInfo.State.RINGING_OUTGOING) {
            logger.debug("Call {} ring timeout", callIdUnsigned(callId));
            endCall(callId, "ring_timeout");
        }
    }

    private static long generateCallId() {
        return new BigInteger(64, new SecureRandom()).longValue();
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        for (var callId : new ArrayList<>(activeCalls.keySet())) {
            endCall(callId, "shutdown");
        }
        synchronized (callEventListeners) {
            callEventListeners.clear();
        }
    }

    // --- Internal call state tracking ---

    static class CallState {

        final long callId;
        volatile CallInfo.State state;
        final RecipientId recipientId;
        volatile Integer deviceId;
        final boolean isOutgoing;
        final GroupId groupId;
        final GroupMasterKey groupMasterKey;
        volatile boolean ringOnJoin = false;
        volatile String groupEraId;
        volatile String inputDeviceName;
        volatile String outputDeviceName;
        volatile Process tunnelProcess;
        volatile PrintWriter controlWriter;
        // Control messages queued before the tunnel process starts
        final List<String> pendingControlMessages = Collections.synchronizedList(new ArrayList<>());
        // Accept deferred until tunnel reports Ringing state
        volatile boolean acceptPending = false;
        // True once the tunnel has reported "Ringing" (ready to accept)
        volatile boolean tunnelRinging = false;
        // Deduplicate concurrent membershipProof requests from RingRTC during join
        final java.util.concurrent.atomic.AtomicBoolean membershipProofInFlight =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        volatile List<String> groupParticipants;
        volatile String groupSpeaker;
        volatile String groupCamera;

        CallState(
                long callId,
                CallInfo.State state,
                RecipientId recipientId,
                final Integer deviceId,
                boolean isOutgoing
        ) {
            this(callId, state, recipientId, deviceId, isOutgoing, null, null);
        }

        CallState(
                long callId,
                CallInfo.State state,
                RecipientId recipientId,
                final Integer deviceId,
                boolean isOutgoing,
                final GroupId groupId,
                final GroupMasterKey groupMasterKey
        ) {
            this.callId = callId;
            this.state = state;
            this.recipientId = recipientId;
            this.deviceId = deviceId;
            this.isOutgoing = isOutgoing;
            this.groupId = groupId;
            this.groupMasterKey = groupMasterKey;
        }

        CallInfo toCallInfo(RecipientAddressResolver addressResolver) {
            final var recipient = recipientId == null
                    ? null
                    : addressResolver.resolveRecipientAddress(recipientId).toApiRecipientAddress();
            return new CallInfo(callId,
                    state,
                    recipient,
                    inputDeviceName,
                    outputDeviceName,
                    isOutgoing,
                    groupId,
                    groupParticipants,
                    groupSpeaker,
                    groupCamera);
        }
    }
}
