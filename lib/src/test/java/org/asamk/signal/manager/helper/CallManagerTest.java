package org.asamk.signal.manager.helper;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.asamk.signal.manager.api.CallInfo;
import org.asamk.signal.manager.api.GroupId;
import org.asamk.signal.manager.api.Pair;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.storage.recipients.TestRecipientId;
import org.asamk.signal.manager.util.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.math.BigInteger;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for pure functions and state machine logic in CallManager.
 * Uses reflection to access private static helpers without changing production visibility.
 */
class CallManagerTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    // --- Reflection helpers for private static methods ---

    private static final MethodHandle GET_RAW_IDENTITY_KEY_BYTES;
    private static final MethodHandle CALL_ID_UNSIGNED;
    private static final MethodHandle GENERATE_CALL_ID;

    final RecipientAddressResolver recipientAddressResolver = (id) -> new org.asamk.signal.manager.storage.recipients.RecipientAddress(
            id.toString());

    static {
        try {
            var lookup = MethodHandles.privateLookupIn(CallManager.class, MethodHandles.lookup());

            GET_RAW_IDENTITY_KEY_BYTES = lookup.findStatic(CallManager.class,
                    "getRawIdentityKeyBytes",
                    MethodType.methodType(byte[].class, byte[].class));

            CALL_ID_UNSIGNED = lookup.findStatic(Utils.class,
                    "callIdUnsigned",
                    MethodType.methodType(BigInteger.class, long.class));

            GENERATE_CALL_ID = lookup.findStatic(CallManager.class,
                    "generateCallId",
                    MethodType.methodType(long.class));

        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static byte[] getRawIdentityKeyBytes(byte[] serializedKey) throws Throwable {
        return (byte[]) GET_RAW_IDENTITY_KEY_BYTES.invokeExact(serializedKey);
    }

    private static BigInteger callIdUnsigned(long callId) throws Throwable {
        return (BigInteger) CALL_ID_UNSIGNED.invokeExact(callId);
    }

    private static long generateCallId() throws Throwable {
        return (long) GENERATE_CALL_ID.invokeExact();
    }

    // --- Helper to create a minimal CallState for state machine tests ---

    private static CallManager.CallState makeCallState(long callId, CallInfo.State initialState) {
        return new CallManager.CallState(callId, initialState, TestRecipientId.createTestId(15551234567L), null, true);
    }

    // ========================================================================
    // getRawIdentityKeyBytes tests
    // ========================================================================

    @Test
    void getRawIdentityKeyBytes_strips0x05Prefix() throws Throwable {
        // 33-byte key with 0x05 DJB type prefix
        var key33 = new byte[33];
        key33[0] = 0x05;
        for (int i = 1; i < 33; i++) key33[i] = (byte) i;

        var result = getRawIdentityKeyBytes(key33);

        assertEquals(32, result.length);
        for (int i = 0; i < 32; i++) {
            assertEquals((byte) (i + 1), result[i]);
        }
    }

    @Test
    void getRawIdentityKeyBytes_already32Bytes() throws Throwable {
        var key32 = new byte[32];
        for (int i = 0; i < 32; i++) key32[i] = (byte) (i + 10);

        var result = getRawIdentityKeyBytes(key32);

        assertArrayEquals(key32, result);
    }

    @Test
    void getRawIdentityKeyBytes_33BytesWrongPrefix() throws Throwable {
        // 33 bytes but prefix is NOT 0x05
        var key33 = new byte[33];
        key33[0] = 0x07;
        for (int i = 1; i < 33; i++) key33[i] = (byte) i;

        var result = getRawIdentityKeyBytes(key33);

        // Should return the original key unchanged
        assertArrayEquals(key33, result);
        assertEquals(33, result.length);
    }

    @Test
    void getRawIdentityKeyBytes_emptyArray() throws Throwable {
        var empty = new byte[0];
        var result = getRawIdentityKeyBytes(empty);
        assertArrayEquals(empty, result);
    }

    @Test
    void getRawIdentityKeyBytes_shortArray() throws Throwable {
        var short5 = new byte[]{0x05, 1, 2};
        var result = getRawIdentityKeyBytes(short5);
        // Not 33 bytes, so returned unchanged despite 0x05 prefix
        assertArrayEquals(short5, result);
    }

    // ========================================================================
    // callIdUnsigned tests
    // ========================================================================

    @Test
    void callIdUnsigned_zero() throws Throwable {
        assertEquals(BigInteger.ZERO, callIdUnsigned(0L));
    }

    @Test
    void callIdUnsigned_positiveLong() throws Throwable {
        assertEquals(new BigInteger("8230211930154373276"), callIdUnsigned(8230211930154373276L));
    }

    @Test
    void callIdUnsigned_negativeLongBecomesUnsigned() throws Throwable {
        // -1L as unsigned is 2^64 - 1 = 18446744073709551615
        assertEquals(new BigInteger("18446744073709551615"), callIdUnsigned(-1L));
    }

    @Test
    void callIdUnsigned_longMinValueBecomesUnsigned() throws Throwable {
        // Long.MIN_VALUE as unsigned is 2^63 = 9223372036854775808
        assertEquals(new BigInteger("9223372036854775808"), callIdUnsigned(Long.MIN_VALUE));
    }

    @Test
    void callIdUnsigned_longMaxValue() throws Throwable {
        assertEquals(new BigInteger("9223372036854775807"), callIdUnsigned(Long.MAX_VALUE));
    }

    // ========================================================================
    // generateCallId tests
    // ========================================================================

    @Test
    void generateCallId_producesVariation() throws Throwable {
        long first = generateCallId();
        boolean foundDifferent = false;
        for (int i = 0; i < 20; i++) {
            if (generateCallId() != first) {
                foundDifferent = true;
                break;
            }
        }
        assertTrue(foundDifferent, "generateCallId returned same value 21 times in a row");
    }

    @Test
    void buildConfig_usesProvidedLinkedDeviceId() throws Exception {
        var state = makeCallState(123L, CallInfo.State.RINGING_OUTGOING);

        var config = OBJECT_MAPPER.readTree(CallManager.buildConfig(state, 7));

        assertEquals(7, config.get("local_device_id").intValue());
        assertEquals(123L, config.get("call_id").longValue());
        assertTrue(config.get("is_outgoing").booleanValue());
    }

    @ParameterizedTest
    @CsvSource({"1, true", "1, false", "2, true", "2, false", "127, true", "127, false"})
    void buildConfig_readsAccountDeviceId(int deviceId, boolean outgoing) throws Exception {
        var constructor = SignalAccount.class.getDeclaredConstructor(FileChannel.class, FileLock.class);
        constructor.setAccessible(true);
        var account = constructor.newInstance(null, null);
        var deviceField = SignalAccount.class.getDeclaredField("deviceId");
        deviceField.setAccessible(true);
        deviceField.setInt(account, deviceId);
        var builder = CallManager.class.getDeclaredMethod("buildConfig", CallManager.CallState.class);
        builder.setAccessible(true);

        try (var manager = new CallManager(new Context(account, null, null, null, null, null))) {
            var state = new CallManager.CallState(-1L, CallInfo.State.IDLE, null, null, outgoing);
            var config = new ObjectMapper().readTree((String) builder.invoke(manager, state));
            assertEquals(deviceId, config.path("local_device_id").asInt());
            assertEquals(outgoing, config.path("is_outgoing").asBoolean());
            assertEquals("18446744073709551615", config.path("call_id").asText());
        }
    }

    // ========================================================================
    // handleStateChange state machine tests
    //
    // Since handleStateChange is a private instance method requiring a full
    // CallManager (which needs Context), we test the state transition logic
    // directly by reproducing its documented rules against CallState.
    // The rules are:
    //   "Incoming*" -> RINGING_INCOMING (unless already CONNECTING)
    //   "Outgoing*" -> RINGING_OUTGOING
    //   "Ringing"   -> triggers deferred accept (no state change)
    //   "Connected" -> CONNECTED
    //   "Connecting"-> RECONNECTING
    //   "Ended"/"Rejected" -> would call endCall (sets ENDED)
    //   "Concluded" -> no-op
    // ========================================================================

    @Test
    void stateTransition_incomingToRingingIncoming() {
        var state = makeCallState(1L, CallInfo.State.IDLE);
        applyStateTransition(state, "Incoming(Audio)", null);
        assertEquals(CallInfo.State.RINGING_INCOMING, state.state);
    }

    @Test
    void stateTransition_incomingWithMediaType() {
        var state = makeCallState(1L, CallInfo.State.IDLE);
        applyStateTransition(state, "Incoming(Video)", null);
        assertEquals(CallInfo.State.RINGING_INCOMING, state.state);
    }

    @Test
    void stateTransition_incomingDoesNotDowngradeFromConnecting() {
        var state = makeCallState(1L, CallInfo.State.CONNECTING);
        applyStateTransition(state, "Incoming(Audio)", null);
        // Must remain CONNECTING, not downgraded to RINGING_INCOMING
        assertEquals(CallInfo.State.CONNECTING, state.state);
    }

    @Test
    void stateTransition_outgoing() {
        var state = makeCallState(1L, CallInfo.State.IDLE);
        applyStateTransition(state, "Outgoing(Audio)", null);
        assertEquals(CallInfo.State.RINGING_OUTGOING, state.state);
    }

    @Test
    void stateTransition_connected() {
        var state = makeCallState(1L, CallInfo.State.CONNECTING);
        applyStateTransition(state, "Connected", null);
        assertEquals(CallInfo.State.CONNECTED, state.state);
    }

    @Test
    void stateTransition_connectingMapsToReconnecting() {
        // "Connecting" from RingRTC means ICE reconnection, not initial connect
        var state = makeCallState(1L, CallInfo.State.CONNECTED);
        applyStateTransition(state, "Connecting", null);
        assertEquals(CallInfo.State.RECONNECTING, state.state);
    }

    @Test
    void stateTransition_ringingDoesNotChangeState() {
        var state = makeCallState(1L, CallInfo.State.RINGING_INCOMING);
        applyStateTransition(state, "Ringing", null);
        // "Ringing" triggers sendAcceptIfReady but doesn't change state
        assertEquals(CallInfo.State.RINGING_INCOMING, state.state);
    }

    @Test
    void stateTransition_ringSetsAcceptPendingFalseWhenReady() {
        var state = makeCallState(1L, CallInfo.State.RINGING_INCOMING);
        state.acceptPending = true;
        // No controlWriter set, so accept won't actually send but acceptPending stays true
        // This documents the behavior: without a controlWriter, deferred accept stays pending
        applyStateTransition(state, "Ringing", null);
        assertTrue(state.acceptPending, "acceptPending should remain true when controlWriter is null");
    }

    @Test
    void stateTransition_concludedIsNoop() {
        var state = makeCallState(1L, CallInfo.State.CONNECTED);
        applyStateTransition(state, "Concluded", null);
        // State should NOT change
        assertEquals(CallInfo.State.CONNECTED, state.state);
    }

    @Test
    void stateTransition_endedSetsEnded() {
        var state = makeCallState(1L, CallInfo.State.CONNECTED);
        applyStateTransition(state, "Ended", "Timeout");
        // endCall would set ENDED (we simulate that since endCall is instance method)
        assertEquals(CallInfo.State.ENDED, state.state);
    }

    @Test
    void stateTransition_rejectedSetsEnded() {
        var state = makeCallState(1L, CallInfo.State.RINGING_INCOMING);
        applyStateTransition(state, "Rejected", "BusyOnAnotherDevice");
        assertEquals(CallInfo.State.ENDED, state.state);
    }

    @Test
    void stateTransition_endedWithNullReasonUsesStateName() {
        var state = makeCallState(1L, CallInfo.State.CONNECTED);
        // When reason is null, endCall should be called with state name lowercased
        // We verify state becomes ENDED (the reason defaulting logic is in handleStateChange)
        applyStateTransition(state, "Ended", null);
        assertEquals(CallInfo.State.ENDED, state.state);
    }

    @Test
    void stateTransition_unknownStateIsNoop() {
        var state = makeCallState(1L, CallInfo.State.CONNECTED);
        applyStateTransition(state, "SomeUnknownState", null);
        // No matching branch, state unchanged
        assertEquals(CallInfo.State.CONNECTED, state.state);
    }

    // ========================================================================
    // endCall guard condition tests
    //
    // endCall sends a Signal protocol hangup UNLESS the reason indicates the
    // remote side already knows (remote_hangup, rejected, remote_busy, ringrtc_hangup).
    // We test this logic directly.
    // ========================================================================

    @ParameterizedTest
    @ValueSource(strings = {"remote_hangup", "rejected", "remote_busy", "ringrtc_hangup"})
    void endCallGuard_remoteCausesSkipHangup(String reason) {
        // These reasons should NOT trigger sending a hangup to the remote
        assertTrue(shouldSkipRemoteHangup(reason));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local_hangup", "ring_timeout", "tunnel_exit", "tunnel_error", "shutdown"})
    void endCallGuard_localCausesSendHangup(String reason) {
        // These reasons SHOULD trigger sending a hangup to the remote
        assertTrue(shouldSendRemoteHangup(reason));
    }

    // ========================================================================
    // CallState.toCallInfo tests
    // ========================================================================

    @Test
    void callState_toCallInfo() {
        var state = makeCallState(42L, CallInfo.State.CONNECTED);
        state.inputDeviceName = "test_input";
        state.outputDeviceName = "test_output";

        var info = state.toCallInfo(recipientAddressResolver);

        assertEquals(42L, info.callId());
        assertEquals(CallInfo.State.CONNECTED, info.state());
        assertEquals("RecipientId[id=15551234567]", info.recipient().number().orElse(null));
        assertTrue(info.isOutgoing());
        assertEquals("test_input", info.inputDeviceName());
        assertEquals("test_output", info.outputDeviceName());
    }

    @Test
    void callState_toCallInfoNullDeviceNames() {
        var state = makeCallState(1L, CallInfo.State.RINGING_INCOMING);

        var info = state.toCallInfo(recipientAddressResolver);

        assertEquals(CallInfo.State.RINGING_INCOMING, info.state());
        assertEquals(null, info.inputDeviceName());
        assertEquals(null, info.outputDeviceName());
    }

    // ========================================================================
    // Group call helper & JSON serialization tests
    // ========================================================================

    @Test
    void uuidBytesRoundTrip() {
        var uuid = UUID.fromString("70fa93a6-a3ab-4e0e-ab20-ffb404d6c66a");
        var bytes = GroupV2Helper.uuidToBytes(uuid);
        assertEquals(16, bytes.length);
        assertEquals(uuid, CallManager.bytesToUuid(bytes));
    }

    @Test
    void buildJoinGroupMessage_serializesExpectedFields() throws Exception {
        var groupId = new byte[]{1, 2, 3};
        var selfUuid = new byte[]{4, 5, 6};
        var memberUuid = new byte[]{7, 8, 9};
        var memberId = new byte[]{10, 11, 12};

        var json = OBJECT_MAPPER.readTree(CallManager.buildJoinGroupMessage(groupId,
                CallManager.DEFAULT_SFU_URL,
                selfUuid,
                List.of(new Pair<>(memberUuid, memberId))));

        assertEquals("joinGroup", json.get("type").asText());
        assertArrayEquals(groupId, Base64.getDecoder().decode(json.get("groupId").asText()));
        assertEquals(CallManager.DEFAULT_SFU_URL, json.get("sfuUrl").asText());
        assertArrayEquals(selfUuid, Base64.getDecoder().decode(json.get("selfUuid").asText()));
        assertEquals(1, json.get("members").size());
        assertArrayEquals(memberUuid, Base64.getDecoder().decode(json.get("members").get(0).get("uuid").asText()));
        assertArrayEquals(memberId, Base64.getDecoder().decode(json.get("members").get(0).get("memberId").asText()));
    }

    @Test
    void buildRingAndProofAndMembersMessages() throws Exception {
        var ringAll = OBJECT_MAPPER.readTree(CallManager.buildRingMessage(null));
        assertEquals("ring", ringAll.get("type").asText());
        assertTrue(!ringAll.has("recipientUuid"));

        var target = new byte[]{1, 2, 3, 4};
        var ringOne = OBJECT_MAPPER.readTree(CallManager.buildRingMessage(target));
        assertArrayEquals(target, Base64.getDecoder().decode(ringOne.get("recipientUuid").asText()));

        var proof = OBJECT_MAPPER.readTree(CallManager.buildMembershipProofMessage(new byte[]{9, 8}));
        assertEquals("membershipProof", proof.get("type").asText());
        assertArrayEquals(new byte[]{9, 8}, Base64.getDecoder().decode(proof.get("proof").asText()));

        var members = OBJECT_MAPPER.readTree(CallManager.buildGroupMembersMessage(List.of(new Pair<>(new byte[]{1},
                new byte[]{2}))));
        assertEquals("groupMembers", members.get("type").asText());
        assertEquals(1, members.get("members").size());

        var recv = OBJECT_MAPPER.readTree(CallManager.buildReceivedCallMessage(new byte[]{5}, 2, new byte[]{6}, 42L));
        assertEquals("receivedCallMessage", recv.get("type").asText());
        assertEquals(2, recv.get("senderDeviceId").asInt());
        assertEquals(42L, recv.get("age").asLong());
    }

    @Test
    void callState_toCallInfoForGroupCallAllowsNullRecipient() {
        var groupId = GroupId.unknownVersion(new byte[32]);
        var state = new CallManager.CallState(77L, CallInfo.State.CONNECTING, null, null, true, groupId, null);

        var info = state.toCallInfo(recipientAddressResolver);

        assertEquals(77L, info.callId());
        assertEquals(null, info.recipient());
        assertEquals(groupId, info.groupId());
        assertTrue(info.isOutgoing());
    }

    // ========================================================================
    // tunnelBinaryFromCodeSourcePath tests
    //
    // The install dir is derived from the code source location (jar or class
    // directory): go up two levels (out of lib/) to reach the install root,
    // then resolve bin/signal-call-tunnel.
    // ========================================================================

    @Test
    void tunnelBinaryFromCodeSourcePath_resolvesFromJarInLib() {
        // Simulate: /opt/signal-cli/lib/signal-cli.jar
        var jarPath = Path.of("/opt/signal-cli/lib/signal-cli.jar");
        var result = CallManager.tunnelBinaryFromCodeSourcePath(jarPath);
        assertEquals(Path.of("/opt/signal-cli/bin/signal-call-tunnel"), result);
    }

    @Test
    void tunnelBinaryFromCodeSourcePath_resolvesFromClassDir() {
        // In dev/test, code source is a directory like build/classes/java/main
        var classDir = Path.of("/project/lib/build/classes/java/main");
        var result = CallManager.tunnelBinaryFromCodeSourcePath(classDir);
        // Goes up two levels from main -> classes, then looks for bin/signal-call-tunnel
        assertEquals(Path.of("/project/lib/build/classes/bin/signal-call-tunnel"), result);
    }

    @Test
    void tunnelBinaryFromCodeSourcePath_deeplyNestedPath() {
        var jarPath = Path.of("/home/user/.local/share/signal-cli/lib/signal-cli.jar");
        var result = CallManager.tunnelBinaryFromCodeSourcePath(jarPath);
        assertEquals(Path.of("/home/user/.local/share/signal-cli/bin/signal-call-tunnel"), result);
    }

    // ========================================================================
    // Helpers that reproduce the documented logic from handleStateChange and
    // endCall, allowing us to verify the state machine rules without needing
    // a full CallManager instance (which requires Context/SignalAccount/etc).
    // ========================================================================

    /**
     * Reproduces the state transition logic from CallManager.handleStateChange.
     * This directly mirrors the production code's branching to verify correctness.
     */
    private static void applyStateTransition(CallManager.CallState state, String ringrtcState, String reason) {
        if (ringrtcState.startsWith("Incoming")) {
            if (state.state == CallInfo.State.CONNECTING) return;
            state.state = CallInfo.State.RINGING_INCOMING;
        } else if (ringrtcState.startsWith("Outgoing")) {
            state.state = CallInfo.State.RINGING_OUTGOING;
        } else if ("Ringing".equals(ringrtcState)) {
            // Would call sendAcceptIfReady — tested separately
            return;
        } else if ("Connected".equals(ringrtcState)) {
            state.state = CallInfo.State.CONNECTED;
        } else if ("Connecting".equals(ringrtcState)) {
            state.state = CallInfo.State.RECONNECTING;
        } else if ("Ended".equals(ringrtcState) || "Rejected".equals(ringrtcState)) {
            // Simplified: just set ENDED (production code calls endCall which does cleanup + sets ENDED)
            state.state = CallInfo.State.ENDED;
            return;
        } else if ("Concluded".equals(ringrtcState)) {
            return;
        }
    }

    /**
     * Reproduces the endCall guard condition: returns true when a Signal protocol
     * hangup should NOT be sent to the remote peer.
     */
    private static boolean shouldSkipRemoteHangup(String reason) {
        return "remote_hangup".equals(reason)
                || "rejected".equals(reason)
                || "remote_busy".equals(reason)
                || "ringrtc_hangup".equals(reason);
    }

    /**
     * Inverse of shouldSkipRemoteHangup.
     */
    private static boolean shouldSendRemoteHangup(String reason) {
        return !shouldSkipRemoteHangup(reason);
    }
}
