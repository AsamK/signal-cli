package org.asamk.signal.manager.syncStorage;

import org.asamk.signal.manager.api.Contact;
import org.asamk.signal.manager.api.Profile;
import org.asamk.signal.manager.internal.JobExecutor;
import org.asamk.signal.manager.jobs.DownloadProfileJob;
import org.asamk.signal.manager.jobs.RefreshRecipientsJob;
import org.asamk.signal.manager.storage.SignalAccount;
import org.asamk.signal.manager.storage.recipients.RecipientAddress;
import org.asamk.signal.manager.util.KeyUtils;
import org.signal.core.models.ServiceId.ACI;
import org.signal.core.models.ServiceId.PNI;
import org.signal.libsignal.protocol.IdentityKey;
import org.signal.libsignal.protocol.InvalidKeyException;
import org.signal.libsignal.zkgroup.InvalidInputException;
import org.signal.libsignal.zkgroup.profiles.ProfileKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.signalservice.api.storage.SignalContactRecord;
import org.whispersystems.signalservice.api.storage.StorageId;
import org.whispersystems.signalservice.internal.storage.protos.ContactRecord;
import org.whispersystems.signalservice.internal.storage.protos.ContactRecord.IdentityState;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import okio.ByteString;

import static org.asamk.signal.manager.util.Utils.firstNonEmpty;
import static org.asamk.signal.manager.util.Utils.firstNonNull;
import static org.asamk.signal.manager.util.Utils.nullIfEmpty;

public class ContactRecordProcessor extends DefaultStorageRecordProcessor<SignalContactRecord> {

    private static final Logger logger = LoggerFactory.getLogger(ContactRecordProcessor.class);

    private static final Pattern E164_PATTERN = Pattern.compile("^\\+[1-9]\\d{6,18}$");

    private final ACI selfAci;
    private final PNI selfPni;
    private final String selfNumber;
    private final SignalAccount account;
    private final Connection connection;
    private final JobExecutor jobExecutor;
    private final Set<StorageId> identityConflictsPendingRepair;

    public ContactRecordProcessor(
            SignalAccount account,
            Connection connection,
            final JobExecutor jobExecutor,
            final Set<StorageId> identityConflictsPendingRepair
    ) {
        this.account = account;
        this.connection = connection;
        this.jobExecutor = jobExecutor;
        this.identityConflictsPendingRepair = identityConflictsPendingRepair;
        this.selfAci = account.getAci();
        this.selfPni = account.getPni();
        this.selfNumber = account.getNumber();
    }

    public void prepare(final Collection<SignalContactRecord> remoteRecords) throws SQLException {
        for (final var remoteRecord : remoteRecords) {
            if (isInvalid(remoteRecord)) {
                continue;
            }
            final var remote = remoteRecord.getProto();
            final var aci = ACI.parseOrNull(remote.aci, remote.aciBinary);
            final var pni = PNI.parseOrNull(remote.pni, remote.pniBinary);
            if (shouldSplitForStorageSync(remote.unregisteredAtTimestamp, aci, pni, remote.e164)) {
                account.getRecipientStore().splitForStorageSyncIfNecessary(connection, aci);
            }
        }
    }

    static boolean shouldSplitForStorageSync(
            final long unregisteredAtTimestamp,
            final ACI aci,
            final PNI pni,
            final String e164
    ) {
        return unregisteredAtTimestamp > 0 && aci != null && pni == null && e164.isEmpty();
    }

    static boolean shouldUseRemoteIdentityKey(
            final boolean isPrimaryDevice,
            final boolean statesDiffer,
            final int remoteIdentityKeySize,
            final int localIdentityKeySize,
            final long localUnregisteredAtTimestamp,
            final boolean unrepairableIdentityKeyConflict
    ) {
        return remoteIdentityKeySize > 0 && (
                statesDiffer || localIdentityKeySize == 0 || localUnregisteredAtTimestamp > 0 || (
                        unrepairableIdentityKeyConflict && !isPrimaryDevice
                )
        );
    }

    @Override
    protected String describeRecord(final SignalContactRecord record) {
        final var proto = record.getProto();
        final var aci = ACI.parseOrNull(proto.aci, proto.aciBinary);
        final var pni = PNI.parseOrNull(proto.pni, proto.pniBinary);
        return "[" + firstNonNull(aci, pni) + "]";
    }

    /**
     * Error cases:
     * - You can't have a contact record without an ACI or PNI.
     * - You can't have a contact record for yourself. That should be an account record.
     * - You can't have a contact record for the deleted contact placeholder. It's only used locally by other clients.
     */
    @Override
    protected boolean isInvalid(SignalContactRecord remoteRecord) {
        final var remote = remoteRecord.getProto();
        final var aci = ACI.parseOrNull(remote.aci, remote.aciBinary);
        final var pni = PNI.parseOrNull(remote.pni, remote.pniBinary);
        final var e164 = nullIfEmpty(remote.e164);
        boolean hasAci = aci != null && aci.isValid();
        boolean hasPni = pni != null && pni.isValid();

        if (!hasAci && !hasPni) {
            logger.debug("Found a ContactRecord with neither an ACI nor a PNI -- marking as invalid.");
            return true;
        } else if (selfAci != null && selfAci.equals(aci) || (
                selfPni != null && selfPni.equals(pni)
        ) || (selfNumber != null && selfNumber.equals(e164))) {
            logger.debug("Found a ContactRecord for ourselves -- marking as invalid.");
            return true;
        } else if (ACI.DELETED_CONTACT.equals(aci)) {
            logger.debug("Found a ContactRecord for the deleted contact placeholder -- marking as invalid.");
            return true;
        } else if (e164 != null && !isValidE164(e164)) {
            logger.debug("Found a record with an invalid E164 ({}). Marking as invalid.", e164);
            return true;
        } else {
            return false;
        }
    }

    @Override
    protected Optional<SignalContactRecord> getMatching(SignalContactRecord remote) throws SQLException {
        final var address = getRecipientAddress(remote.getProto());
        final var recipientId = account.getRecipientStore().resolveRecipient(connection, address);
        final var recipient = account.getRecipientStore().getRecipient(connection, recipientId);

        final var identifier = recipient.getAddress().getIdentifier();
        final var identity = account.getIdentityKeyStore().getIdentityInfo(connection, identifier);
        final var storageId = account.getRecipientStore().getStorageId(connection, recipientId);

        return Optional.of(new SignalContactRecord(storageId,
                StorageSyncModels.localToRemoteRecord(recipient, identity)));
    }

    @Override
    protected SignalContactRecord merge(SignalContactRecord remoteRecord, SignalContactRecord localRecord) {
        final var remote = remoteRecord.getProto();
        final var local = localRecord.getProto();

        String profileGivenName;
        String profileFamilyName;
        if (!remote.givenName.isEmpty() || !remote.familyName.isEmpty()) {
            profileGivenName = remote.givenName;
            profileFamilyName = remote.familyName;
        } else {
            profileGivenName = local.givenName;
            profileFamilyName = local.familyName;
        }

        IdentityState identityState;
        ByteString identityKey;

        // Parse ACI/PNI first so we can determine if contact has identity
        final var localAci = ACI.parseOrNull(local.aci, local.aciBinary);
        final var localPni = PNI.parseOrNull(local.pni, local.pniBinary);
        final var remoteAci = ACI.parseOrNull(remote.aci, remote.aciBinary);
        final var remotePni = PNI.parseOrNull(remote.pni, remote.pniBinary);

        final var hasLocalIdentity = localAci != null || localPni != null;
        final var hasRemoteIdentity = remoteAci != null || remotePni != null;

        final var remoteIdentityKeySize = remote.identityKey.size();
        final var localIdentityKeySize = local.identityKey.size();
        final var statesDiffer = remote.identityState != local.identityState;
        final var identityKeysExistAndConflict = remoteIdentityKeySize > 0
                && localIdentityKeySize > 0
                && !remote.identityKey.equals(local.identityKey);
        final var conflictAci = firstNonNull(localAci, remoteAci);
        final var unrepairableIdentityKeyConflict = identityKeysExistAndConflict && conflictAci == null;

        if (shouldUseRemoteIdentityKey(account.isPrimaryDevice(),
                statesDiffer,
                remoteIdentityKeySize,
                localIdentityKeySize,
                local.unregisteredAtTimestamp,
                unrepairableIdentityKeyConflict)) {
            identityState = remote.identityState;
            identityKey = remote.identityKey;
        } else {
            identityState = local.identityState;
            if (hasLocalIdentity && localIdentityKeySize > 0) {
                identityKey = local.identityKey;
            } else {
                identityKey = ByteString.EMPTY;
            }
        }

        PNI pni;
        String e164;
        if (account.isPrimaryDevice()) {
            final var e164sMatchButPnisDont = !local.e164.isEmpty()
                    && local.e164.equals(remote.e164)
                    && localPni != null
                    && remotePni != null
                    && !localPni.equals(remotePni);

            final var pnisMatchButE164sDont = localPni != null
                    && localPni.equals(remotePni)
                    && !local.e164.isEmpty()
                    && !remote.e164.isEmpty()
                    && !local.e164.equals(remote.e164);

            if (e164sMatchButPnisDont || pnisMatchButE164sDont) {
                if (e164sMatchButPnisDont) {
                    logger.debug("Matching E164s, but the PNIs differ! Trusting our local pair.");
                } else if (pnisMatchButE164sDont) {
                    logger.debug("Matching PNIs, but the E164s differ! Trusting our local pair.");
                }
                jobExecutor.enqueueJob(new RefreshRecipientsJob());
                pni = localPni;
                e164 = local.e164;
            } else {
                pni = firstNonNull(remotePni, localPni);
                e164 = firstNonEmpty(remote.e164, local.e164);
            }
        } else {
            pni = firstNonNull(remotePni, localPni);
            e164 = firstNonEmpty(remote.e164, local.e164);
        }

        if (identityKeysExistAndConflict) {
            if (conflictAci != null) {
                logger.debug("Identity keys conflict for {}. Enqueueing a profile fetch.", conflictAci);
                jobExecutor.enqueueJob(new DownloadProfileJob(new RecipientAddress(conflictAci, pni, e164), true));
            } else {
                logger.debug("Identity keys conflict for {}. No ACI, so no profile fetch is possible.", localPni);
            }
        } else if (identityKey.size() > 0 && remoteIdentityKeySize == 0) {
            logger.debug("Remote identity key is missing for {}. Keeping ours.", firstNonNull(localAci, localPni));
        }

        final var remoteProfileKey = remote.profileKey.size() == 0
                || KeyUtils.profileKeyOrNull(remote.profileKey.toByteArray()) == null
                ? ByteString.EMPTY
                : remote.profileKey;
        final var mergedBuilder = remote.newBuilder()
                .e164(e164)
                .givenName(profileGivenName)
                .familyName(profileFamilyName)
                .systemGivenName(account.isPrimaryDevice() ? local.systemGivenName : remote.systemGivenName)
                .systemFamilyName(account.isPrimaryDevice() ? local.systemFamilyName : remote.systemFamilyName)
                .systemNickname(remote.systemNickname)
                .profileKey(firstNonEmpty(remoteProfileKey, local.profileKey))
                .username(firstNonEmpty(remote.username, local.username))
                .identityState(identityState)
                .identityKey(identityKey)
                .blocked(remote.blocked)
                .blockedAtTimestamp(remote.blockedAtTimestamp)
                .whitelisted(remote.whitelisted)
                .archived(remote.archived)
                .markedUnread(remote.markedUnread)
                .mutedUntilTimestamp(remote.mutedUntilTimestamp)
                .hideStory(remote.hideStory)
                .unregisteredAtTimestamp(remote.unregisteredAtTimestamp)
                .hidden(remote.hidden)
                .pniSignatureVerified((remote.pniSignatureVerified || local.pniSignatureVerified)
                        && pni != null
                        && pni.isValid())
                .nickname(remote.nickname)
                .note(remote.note)
                .avatarColor(remote.avatarColor);
        if (remote.aci.isEmpty() && remote.aciBinary.size() == 0) {
            mergedBuilder.aci(localAci == null ? remote.aci : localAci.toString())
                    .aciBinary(localAci == null ? remote.aciBinary : localAci.toByteString());
        } else {
            if (!remote.aci.isEmpty()) {
                mergedBuilder.aci(localAci == null ? remote.aci : localAci.toString());
            }
            if (remote.aciBinary.size() > 0) {
                mergedBuilder.aciBinary(localAci == null ? remote.aciBinary : localAci.toByteString());
            }
        }
        if (remote.pni.isEmpty() && remote.pniBinary.size() == 0) {
            mergedBuilder.pni(pni == null ? "" : pni.toStringWithoutPrefix())
                    .pniBinary(pni == null ? ByteString.EMPTY : pni.toByteStringWithoutPrefix());
        } else {
            if (!remote.pni.isEmpty()) {
                mergedBuilder.pni(pni == null ? "" : pni.toStringWithoutPrefix());
            }
            if (remote.pniBinary.size() > 0) {
                mergedBuilder.pniBinary(pni == null ? ByteString.EMPTY : pni.toByteStringWithoutPrefix());
            }
        }
        final var merged = mergedBuilder.build();

        final var matchesRemote = doProtosMatch(merged, remote);
        if (matchesRemote) {
            return remoteRecord;
        }

        final var matchesLocal = doProtosMatch(merged, local);
        if (matchesLocal) {
            if (identityKeysExistAndConflict && conflictAci != null) {
                identityConflictsPendingRepair.add(localRecord.getId());
            }
            return localRecord;
        }

        return new SignalContactRecord(StorageId.forContact(KeyUtils.createRawStorageId()), mergedBuilder.build());
    }

    @Override
    protected void insertLocal(SignalContactRecord record) throws SQLException {
        StorageRecordUpdate<SignalContactRecord> update = new StorageRecordUpdate<>(null, record);
        updateLocal(update);
    }

    @Override
    protected void updateLocal(StorageRecordUpdate<SignalContactRecord> update) throws SQLException {
        final var contactRecord = update.newRecord();
        final var contactProto = contactRecord.getProto();
        final var address = getRecipientAddress(contactProto);
        final var recipientId = account.getRecipientStore().resolveRecipientTrusted(connection, address);
        final var recipient = account.getRecipientStore().getRecipient(connection, recipientId);

        final var contact = recipient.getContact();
        final var blocked = contact != null && contact.isBlocked();
        final var profileShared = contact != null && contact.isProfileSharingEnabled();
        final var archived = contact != null && contact.isArchived();
        final var hidden = contact != null && contact.isHidden();
        final var hideStory = contact != null && contact.hideStory();
        final var muteUntil = contact == null ? 0 : contact.muteUntil();
        final var unregisteredTimestamp = contact == null || contact.unregisteredTimestamp() == null
                ? 0
                : contact.unregisteredTimestamp();
        final var contactGivenName = contact == null ? null : contact.givenName();
        final var contactFamilyName = contact == null ? null : contact.familyName();
        final var contactNickName = contact == null ? null : contact.nickName();
        final var contactNickGivenName = contact == null ? null : contact.nickNameGivenName();
        final var contactNickFamilyName = contact == null ? null : contact.nickNameFamilyName();
        final var contactNote = contact == null ? null : contact.note();
        final var blockedAt = contact == null ? 0 : contact.blockedAt();
        if (blocked != contactProto.blocked
                || blockedAt != contactProto.blockedAtTimestamp
                || profileShared != contactProto.whitelisted
                || archived != contactProto.archived
                || hidden != contactProto.hidden
                || hideStory != contactProto.hideStory
                || muteUntil != contactProto.mutedUntilTimestamp
                || unregisteredTimestamp != contactProto.unregisteredAtTimestamp
                || !Objects.equals(nullIfEmpty(contactProto.systemGivenName), contactGivenName)
                || !Objects.equals(nullIfEmpty(contactProto.systemFamilyName), contactFamilyName)
                || !Objects.equals(nullIfEmpty(contactProto.systemNickname), contactNickName)
                || !Objects.equals(nullIfEmpty(contactProto.nickname == null ? "" : contactProto.nickname.given),
                contactNickGivenName)
                || !Objects.equals(nullIfEmpty(contactProto.nickname == null ? "" : contactProto.nickname.family),
                contactNickFamilyName)
                || !Objects.equals(nullIfEmpty(contactProto.note), contactNote)) {
            logger.debug("Storing new or updated contact {}", recipientId);
            final var contactBuilder = contact == null ? Contact.newBuilder() : Contact.newBuilder(contact);
            final var newContact = contactBuilder.withIsBlocked(contactProto.blocked)
                    .withBlockedAt(contactProto.blocked ? contactProto.blockedAtTimestamp : 0)
                    .withIsProfileSharingEnabled(contactProto.whitelisted)
                    .withIsArchived(contactProto.archived)
                    .withIsHidden(contactProto.hidden)
                    .withMuteUntil(contactProto.mutedUntilTimestamp)
                    .withHideStory(contactProto.hideStory)
                    .withGivenName(nullIfEmpty(contactProto.systemGivenName))
                    .withFamilyName(nullIfEmpty(contactProto.systemFamilyName))
                    .withNickName(nullIfEmpty(contactProto.systemNickname))
                    .withNickNameGivenName(nullIfEmpty(contactProto.nickname == null
                            ? null
                            : contactProto.nickname.given))
                    .withNickNameFamilyName(nullIfEmpty(contactProto.nickname == null
                            ? null
                            : contactProto.nickname.family))
                    .withNote(nullIfEmpty(contactProto.note))
                    .withUnregisteredTimestamp(contactProto.unregisteredAtTimestamp == 0
                            ? null
                            : contactProto.unregisteredAtTimestamp);
            account.getRecipientStore().storeContact(connection, recipientId, newContact.build());
        }

        final var profile = recipient.getProfile();
        final var profileGivenName = profile == null ? null : profile.getGivenName();
        final var profileFamilyName = profile == null ? null : profile.getFamilyName();
        if (!Objects.equals(nullIfEmpty(contactProto.givenName), profileGivenName) || !Objects.equals(nullIfEmpty(
                contactProto.familyName), profileFamilyName)) {
            final var profileBuilder = profile == null ? Profile.newBuilder() : Profile.newBuilder(profile);
            final var newProfile = profileBuilder.withGivenName(nullIfEmpty(contactProto.givenName))
                    .withFamilyName(nullIfEmpty(contactProto.familyName))
                    .build();
            account.getRecipientStore().storeProfile(connection, recipientId, newProfile);
        }
        if (contactProto.profileKey.size() > 0) {
            try {
                logger.trace("Storing profile key {}", recipientId);
                final var profileKey = new ProfileKey(contactProto.profileKey.toByteArray());
                account.getRecipientStore().storeProfileKey(connection, recipientId, profileKey);
            } catch (InvalidInputException e) {
                logger.warn("Received invalid contact profile key from storage");
            }
        }
        if (contactProto.identityKey.size() > 0 && address.aci().isPresent()) {
            try {
                logger.trace("Storing identity key {}", recipientId);
                final var identityKey = new IdentityKey(contactProto.identityKey.toByteArray());
                account.getIdentityKeyStore().saveIdentity(connection, address.aci().get(), identityKey);

                final var trustLevel = StorageSyncModels.remoteToLocal(contactProto.identityState);
                if (trustLevel != null) {
                    account.getIdentityKeyStore()
                            .setIdentityTrustLevel(connection, address.aci().get(), identityKey, trustLevel);
                }
            } catch (InvalidKeyException e) {
                logger.warn("Received invalid contact identity key from storage");
            }
        }
        account.getRecipientStore()
                .storePniSignatureVerified(connection, recipientId, contactProto.pniSignatureVerified);
        account.getRecipientStore()
                .storeStorageRecord(connection, recipientId, contactRecord.getId(), contactProto.encode());
    }

    private static RecipientAddress getRecipientAddress(final ContactRecord contactRecord) {
        return new RecipientAddress(ACI.parseOrNull(contactRecord.aci, contactRecord.aciBinary),
                PNI.parseOrNull(contactRecord.pni, contactRecord.pniBinary),
                nullIfEmpty(contactRecord.e164),
                nullIfEmpty(contactRecord.username));
    }

    @Override
    public int compare(SignalContactRecord lhsRecord, SignalContactRecord rhsRecord) {
        final var lhs = lhsRecord.getProto();
        final var rhs = rhsRecord.getProto();
        final var lhsAci = ACI.parseOrNull(lhs.aci, lhs.aciBinary);
        final var rhsAci = ACI.parseOrNull(rhs.aci, rhs.aciBinary);
        final var lhsPni = PNI.parseOrNull(lhs.pni, lhs.pniBinary);
        final var rhsPni = PNI.parseOrNull(rhs.pni, rhs.pniBinary);
        if ((
                (lhsAci != null && Objects.equals(lhsAci, rhsAci))
        ) || (
                !lhs.e164.isEmpty() && Objects.equals(lhs.e164, rhs.e164)
        ) || (
                (lhsPni != null && Objects.equals(lhsPni, rhsPni))
        )) {
            return 0;
        } else {
            return 1;
        }
    }

    private static boolean isValidE164(String value) {
        return E164_PATTERN.matcher(value).matches();
    }

    private static boolean doProtosMatch(ContactRecord merged, ContactRecord other) {
        return Arrays.equals(merged.encode(), other.encode());
    }
}
