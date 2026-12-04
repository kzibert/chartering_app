package com.chartering.service.parser;

import com.chartering.audit.ChangeContext;
import com.chartering.model.*;
import com.chartering.repository.*;
import com.chartering.service.Text;
import com.chartering.service.lookup.VesselLookupService;
import com.chartering.tenancy.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The timed passes that keep the waiting queue true as the records move on their own: a sender
 * named after the fact, a hull identified by a later lookup, a probable duplicate that has become
 * certain, a particulars question converted to the record it now describes.
 *
 * <p>Split out of {@link IntakeService}, which decides what an arrival means when it comes in. These
 * run from {@code IntakeReconcileRunner} against what is already filed.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class IntakeHousekeeping {

    private final IntakeItemRepository items;
    private final CargoSourceRepository cargoSources;
    private final CargoRepository cargoes;
    private final VesselRepository vessels;
    private final VesselPositionRepository positions;
    private final IntakePasteService paste;
    private final VesselLookupService lookups;
    private final CompanyDirectoryVersion directory;
    private final IntakeArrivals arrivals;
    private final IntakeRecords records;
    private final IntakeItems itemStore;

    /**
     * The directory version each desk's board posts were last read at. In memory on purpose: a
     * restart costs one full pass, which is cheap. A desk's entry is written after its commit and
     * read by the reconcile timer, so it is a concurrent map.
     */
    private final Map<Long, CompanyDirectoryVersion.Version> postsCheckedAt = new ConcurrentHashMap<>();

    // ------------------------------------------------------------------ late attribution

    /**
     * Name the sender on what was filed before anybody could.
     *
     * <p><b>The gap this closes.</b> A position or a cargo read off a board is filed at once,
     * with a null reporter where the signature names a firm nobody here has met, and the
     * {@code COMPANY_DETAILS} question raised beside it is what brings the firm on file. But
     * answering it only helped the <em>next</em> list: the rows already filed kept their null,
     * so AGN LAGERTHA sat on Open Fleet from nobody, with Pge Shipping created from the very
     * post that listed her. Mail has the same gap by a different door — an address becomes a
     * contact a week after the circular it sent, the mailbox re-links the message, and the
     * position read out of it never hears.
     *
     * <p><b>The arrival is asked again, with the same rule it was asked with.</b> For mail that
     * is the message's sender as the mailbox now resolves it; for a post it is the signature,
     * read and matched exactly as the sweep reads it — identity evidence or nothing, never a
     * resemblance. So this cannot name a firm the sweep would not have named had the firm been
     * on file that morning, and a signature still matching nobody stays null, as before.
     *
     * <p>Only nulls are written. A reporter somebody set, or one the sweep found, is an answer
     * already, and a second reading has no standing to replace it. The cargo's broker is filled
     * on the same rule as at intake — the firm it reached us through — and only where empty.
     *
     * <p><b>A reporter arriving late can make two readings one reporter's.</b> Superseding is
     * scoped to the reporter, so two LIVE rows for one hull that were "nobody" and "FEYZ" are
     * both current, while two that are both FEYZ's are a list and its correction. The older
     * of those is superseded here, as it would have been had the reporter been known on the day.
     *
     * <p><b>Board posts are read again only when the desk's companies, people or addresses have
     * changed.</b> A post's signature is the one arrival here that costs a read of the firm list
     * (see {@code CompanyMatcher}), and a firm not on file stays not on file on every tick until
     * somebody adds it. So a post is re-read only when {@link CompanyDirectoryVersion} has moved
     * since the desk's posts were last read. Mail is always re-read: its sender is one indexed
     * lookup, and it is the mailbox that changes it.
     *
     * @return how many rows gained a reporter or a broker
     */
    @Transactional
    public int attributeUnreported() {
        // One circular files a dozen positions and a cargo; its signature is read once.
        Map<String, Optional<Arrival>> seen = new java.util.HashMap<>();

        // Read before anything else, so a directory change made while this pass runs is seen by
        // the next tick rather than lost. With no desk on the thread nothing is recorded for it,
        // so its posts are read every time: the safe answer, and not one a request reaches.
        Optional<Long> tenant = TenantContext.current();
        CompanyDirectoryVersion.Version version = directory.current();
        boolean rereadPosts = tenant.isEmpty() || !version.equals(postsCheckedAt.get(tenant.get()));

        int written = 0;
        List<VesselPosition> unreported = new ArrayList<>(positions.findUnreportedFromMail());
        if (rereadPosts) unreported.addAll(positions.findUnreportedFromPost());
        Set<List<Long>> reporters = new java.util.HashSet<>();
        for (VesselPosition p : unreported) {
            Optional<Arrival> a = namedSender(seen, p.getSourceMailMessage(), p.getSourceFeedItem());
            if (a.isEmpty()) continue;
            p.setReportedByCompany(a.get().company());
            if (p.getReportedByPerson() == null) p.setReportedByPerson(a.get().person());
            reporters.add(List.of(p.getVessel().getId(), a.get().company().getId()));
            written++;
        }
        for (List<Long> pair : reporters) {
            List<VesselPosition> live = positions.findByVesselIdOrderByReportedAtDesc(pair.get(0)).stream()
                    .filter(p -> p.getStatus() == PositionStatus.LIVE)
                    .filter(p -> p.getReportedByCompany() != null
                            && pair.get(1).equals(p.getReportedByCompany().getId()))
                    .toList();
            for (int i = 1; i < live.size(); i++) live.get(i).setStatus(PositionStatus.SUPERSEDED);
        }

        List<CargoSource> sources = new ArrayList<>(cargoSources.findUnreportedFromMail());
        if (rereadPosts) sources.addAll(cargoSources.findUnreportedFromPost());
        for (CargoSource src : sources) {
            Optional<Arrival> a = namedSender(seen, src.getMailMessage(), src.getFeedItem());
            if (a.isEmpty()) continue;
            src.setReportedByCompany(a.get().company());
            if (src.getReportedByPerson() == null) src.setReportedByPerson(a.get().person());
            written++;
        }

        List<Cargo> unbrokered = new ArrayList<>(cargoes.findUnbrokeredFromMail());
        if (rereadPosts) unbrokered.addAll(cargoes.findUnbrokeredFromPost());
        if (!unbrokered.isEmpty()) {
            ChangeContext.describe("Intake: broker named once the sender was on file");
        }
        for (Cargo c : unbrokered) {
            Optional<Arrival> a = namedSender(seen, c.getSourceMailMessage(), c.getSourceFeedItem());
            if (a.isEmpty()) continue;
            c.setBrokerCompany(a.get().company());
            if (c.getBrokerPerson() == null) c.setBrokerPerson(a.get().person());
            written++;
        }

        tenant.ifPresent(t -> rememberCheck(t, version));
        return written;
    }

    /**
     * Records the directory version a desk's posts were last read at, once this pass's writes
     * have committed. Recording it earlier would let a failed commit leave posts unread until the
     * next directory change; outside a transaction there is nothing to wait for, so it is at once.
     */
    private void rememberCheck(Long tenant, CompanyDirectoryVersion.Version version) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            postsCheckedAt.put(tenant, version);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                postsCheckedAt.put(tenant, version);
            }
        });
    }

    /** The arrival behind a row, only where it now names a firm. */
    private Optional<Arrival> namedSender(Map<String, Optional<Arrival>> seen, MailMessage m, FeedItem post) {
        String key = m != null ? "mail:" + m.getId() : "post:" + post.getId();
        return seen.computeIfAbsent(key, k -> {
            Arrival a = m != null ? Arrival.of(m) : arrivals.arrivalOf(post);
            return a.company() == null ? Optional.empty() : Optional.of(a);
        });
    }

    /**
     * Turn "is this a new ship?" into "her particulars disagree", wherever the number says so.
     *
     * <p><b>An IMO is identity.</b> Two records carrying one IMO are one hull, with no room
     * for judgement in it — so a {@code NEW_VESSEL} item whose lookup came back with a number
     * this database already holds is not a question about whether to create a ship. It is a
     * question about a ship we have, under a name nobody here recognised, which is exactly
     * what a {@code VESSEL_FIELDS} item is for. The screen used to say so in a paragraph and
     * then leave the reader to close the drawer and go and link her by hand; seventeen of the
     * forty-one hulls waiting in this queue were that.
     *
     * <p><b>What converting does and does not decide.</b> It changes which question is asked,
     * not what is written to her: every field still waits for a person, and the rename reads
     * as an ordinary row in the table — "Name: CELIA → LIUDMILA" — which is the honest shape
     * of it. The position is filed on her, because that is an <em>add</em> and the perishable
     * half the desk is waiting for; if the identification were wrong, tomorrow's list
     * supersedes it, which is the whole reason positions are append-only.
     *
     * <p>The former name is deliberately not filed here. That is a claim about identity which
     * outlives this item and steers every future match, and it is written by accepting the
     * name row — a person's decision, on the screen that shows them both names.
     *
     * <p>{@code LOOKUP_IMO} says where the identification came from, so the drawer can show
     * the lookup's own confidence beside it. The IMO-to-hull step is certain; whether the
     * source was talking about this email's ship is the part worth a reader's eye, and a
     * name-only match says so on the card.
     */
    @Transactional
    public int reconcileIdentifiedHulls() {
        int converted = 0;
        for (IntakeItem item : items.pendingOfKind(IntakeItemKind.NEW_VESSEL)) {
            try {
                if (convertToFieldsReview(item)) converted++;
            } catch (Exception e) {
                // One item must not stop the rest: this runs unattended after every pass.
                log.warn("Could not reconcile intake item {}: {}", item.getId(), e.toString());
            }
        }
        return converted;
    }

    /**
     * Put every waiting particulars, company and cargo question on the right side of the queue again.
     *
     * <p><b>Why it runs on a timer rather than only when mail arrives.</b> Whether a question is
     * minor depends on the record as much as on the email, and the record moves on its own: a
     * phone added on the People tab, a deadweight corrected on the vessel form, a decision taken
     * on another item about the same hull. An item raised last week under last week's record is
     * weighed again here, the same way the drawer re-asks its rows each time it opens — and the
     * items that were waiting when this rule arrived are weighed for the first time.
     *
     * <p>The same pass also tidies what the rules no longer allow to wait: placeholder slots are
     * closed, a hull with two particulars questions is folded into one, and a particulars question
     * with nothing left to decide is closed rather than left as an empty card. Those closures are
     * not counted, because they do not move anything between the queue and Minor updates.
     *
     * @return how many items changed sides
     */
    @Transactional
    public int reweighPending() {
        int moved = 0;
        // A placeholder slot that reached the queue before it was skipped at intake (or that a
        // lookup or an older rule let through): nothing to decide about a ship that is not named.
        // Closed as a discard, so the same name is not raised again either.
        for (IntakeItem item : items.pendingOfKind(IntakeItemKind.NEW_VESSEL)) {
            try {
                IntakePayloads.NewVessel payload = itemStore.read(item, IntakePayloads.NewVessel.class);
                if (payload == null || payload.vessel() == null || !IntakeService.unnominated(payload.vessel())) continue;
                IntakeItems.closeWithNote(item, IntakeItemStatus.REJECTED, IntakeService.PLACEHOLDER_CLOSED);
                items.save(item);
            } catch (Exception e) {
                log.warn("Could not close placeholder intake item {}: {}", item.getId(), e.toString());
            }
        }
        List<IntakeItem> particulars = items.pendingOfKind(IntakeItemKind.VESSEL_FIELDS);
        foldDuplicateParticulars(particulars);
        for (IntakeItem item : particulars) {
            try {
                // Folded into an older question just above; nothing left to weigh on it.
                if (item.getStatus() != IntakeItemStatus.PENDING) continue;
                IntakePayloads.VesselFields payload = itemStore.read(item, IntakePayloads.VesselFields.class);
                if (payload == null || payload.vesselId() == null || payload.vessel() == null) continue;
                Vessel vessel = vessels.findById(payload.vesselId()).orElse(null);
                if (vessel == null) continue;
                List<FieldDiff> rows = itemStore.shown(item, vessel, payload);
                // Every row settled by an earlier answer: the item would be an empty card, and
                // allMinor() reads empty as "not minor", so it would sit in Needs review forever.
                if (rows.isEmpty()) {
                    IntakeItems.closeWithNote(item, IntakeItemStatus.ACCEPTED, IntakeService.NOTHING_LEFT);
                    items.save(item);
                    continue;
                }
                boolean minor = VesselReviewPolicy.allMinor(rows);
                if (minor != item.isMinor()) {
                    item.setMinor(minor);
                    moved++;
                }
            } catch (Exception e) {
                log.warn("Could not re-weigh intake item {}: {}", item.getId(), e.toString());
            }
        }
        for (IntakeItem item : items.pendingOfKind(IntakeItemKind.COMPANY_DETAILS)) {
            try {
                IntakePayloads.CompanyDetails payload = itemStore.read(item, IntakePayloads.CompanyDetails.class);
                if (payload == null || payload.draft() == null) continue;
                boolean minor = item.getCompanyId() != null && CompanyStyleIntake.isMinor(
                        item.getCompanyId(), payload.draft(),
                        paste.compare(CompanyStyleIntake.requestFor(item.getCompanyId(), payload.draft())));
                if (minor != item.isMinor()) {
                    item.setMinor(minor);
                    moved++;
                }
            } catch (Exception e) {
                log.warn("Could not re-weigh intake item {}: {}", item.getId(), e.toString());
            }
        }
        for (IntakeItem item : items.pendingOfKind(IntakeItemKind.CARGO_MERGE)) {
            try {
                if (reweighCargoMerge(item)) moved++;
            } catch (Exception e) {
                log.warn("Could not re-weigh intake item {}: {}", item.getId(), e.toString());
            }
        }
        return moved;
    }

    /**
     * One waiting cargo merge, against the cargo it is stacked on as it stands now.
     *
     * <p>Every such question is minor, because the cargo's drawer is where it gets answered. And
     * one whose anchors have since come out CERTAIN is merged here rather than left to be asked:
     * the sender can become certain after the fact, when the same firm's earlier enquiry is
     * folded in or the cargo gains the figure this reading carries. The merge is the same one an
     * ACCEPT makes, and the item is closed as answered with a note saying it was automatic, so
     * the person reviewing sees what was done rather than a question that was never asked.
     *
     * <p>Only the item's own cargo is read, by id, and its sources: the cost scales with the
     * waiting merges, not with the cargoes table.
     *
     * @return whether the item changed side (minor flipped, or merged and answered)
     */
    private boolean reweighCargoMerge(IntakeItem item) {
        boolean changed = !item.isMinor();
        item.setMinor(true);

        IntakePayloads.CargoMerge payload = itemStore.read(item, IntakePayloads.CargoMerge.class);
        Cargo existing = item.getCargoId() == null ? null
                : cargoes.findById(item.getCargoId()).orElse(null);
        // A cargo since fixed, failed or withdrawn is no longer one the desk is working, so
        // nothing is folded into it; the question stays for a person to look at.
        if (payload == null || payload.cargo() == null || existing == null
                || !existing.getStatus().isRecognisedOnArrival()) {
            if (changed) items.save(item);
            return changed;
        }

        ResolvedCargo resolved = records.resolve(payload.cargo());
        // Who sent it is asked of the item's own source rows, which carry the firm, and then of
        // this one cargo's sources. Not through arrivalsOf: that loads every source's message,
        // both bodies and all, and this runs on a timer over every waiting merge - the read that
        // is billed as transfer (CLAUDE.md, "Database transfer"). The messages are loaded only
        // below, for the rare item that is actually merged.
        List<Long> senderIds = arrivals.sendersOf(item).stream()
                .filter(java.util.Objects::nonNull).map(Company::getId).toList();
        Set<Long> sourced = !senderIds.isEmpty()
                && cargoSources.existsByCargoIdAndReportedByCompanyIdIn(existing.getId(), senderIds)
                ? Set.of(existing.getId()) : Set.of();

        Optional<CargoMatcher.Candidate> found =
                CargoMatcher.findDuplicate(resolved, List.of(existing), sourced);
        if (found.isEmpty() || !found.get().certain()) {
            if (changed) items.save(item);
            return changed;
        }

        ChangeContext.describe("Intake: CARGO_MERGE merged automatically");
        String note = IntakeRecords.truncateNote("Merged automatically: "
                + String.join("; ", found.get().reasons()));
        records.mergeCargoMerge(existing, resolved, arrivals.arrivalsOf(item), note);
        item.setStatus(IntakeItemStatus.ACCEPTED);
        item.setResolvedAt(OffsetDateTime.now());
        item.setResolvedBy(null);
        item.setResolutionNote(note);
        items.save(item);
        return true;
    }

    /**
     * Fold any second or later particulars question about one hull into the oldest of them.
     *
     * <p><b>Why this pass exists alongside the checks on the way in.</b> The checks stop a second
     * question being raised, but they cannot touch rows already waiting. Live data had three
     * hulls with two or three pending particulars questions each, carrying identical diffs, from
     * before the checks covered every path. This pass brings those rows into line, and the checks
     * keep new ones from appearing.
     *
     * <p>The newer question's figures and sources go into the oldest through the same merge an
     * arriving email uses, so nothing a reviewer had to read is lost, and the newer row is closed
     * with a note saying where it went.
     *
     * <p>Loads each parse only to copy its sources, which is the one place the reweigh pass needs
     * one; the lazy reference costs nothing where no duplicate exists.
     *
     * @param waiting the pending particulars questions, oldest first
     */
    private void foldDuplicateParticulars(List<IntakeItem> waiting) {
        Map<Long, List<IntakeItem>> byVessel = new LinkedHashMap<>();
        for (IntakeItem item : waiting) {
            if (item.getVesselId() != null) {
                byVessel.computeIfAbsent(item.getVesselId(), k -> new ArrayList<>()).add(item);
            }
        }
        for (List<IntakeItem> group : byVessel.values()) {
            if (group.size() < 2) continue;
            IntakeItem oldest = group.get(0);
            for (IntakeItem newer : group.subList(1, group.size())) {
                try {
                    IntakePayloads.VesselFields keep = itemStore.read(oldest, IntakePayloads.VesselFields.class);
                    IntakePayloads.VesselFields later = itemStore.read(newer, IntakePayloads.VesselFields.class);
                    if (keep == null || later == null || later.vessel() == null) continue;
                    itemStore.mergeInto(oldest, keep, later.matchedBy(), later.vessel(),
                            new VesselFieldDiff.Result(
                                    later.diffs() == null ? List.of() : later.diffs(),
                                    later.filled() == null ? List.of() : later.filled()));
                    itemStore.foldSources(newer, oldest);
                    IntakeItems.closeWithNote(newer, IntakeItemStatus.ACCEPTED, IntakeItems.mergedInto(oldest.getId()));
                    items.save(newer);
                } catch (Exception e) {
                    log.warn("Could not fold intake item {} into {}: {}",
                            newer.getId(), oldest.getId(), e.toString());
                }
            }
        }
    }

    private boolean convertToFieldsReview(IntakeItem item) {
        VesselLookup row = lookups.forItem(item.getId()).orElse(null);
        if (row == null || !VesselLookup.STATUS_OK.equals(row.getStatus())) return false;
        Vessel vessel = lookups.alreadyOnFile(row).orElse(null);
        if (vessel == null) return false;

        IntakePayloads.NewVessel payload = itemStore.read(item, IntakePayloads.NewVessel.class);
        if (payload == null || payload.vessel() == null) return false;

        VesselFieldDiff.Result diff = VesselFieldDiff.compare(vessel, payload.vessel());
        // One pending particulars question per vessel, on this path too. A hull already asking
        // a question about her particulars takes this one as a merge: the same rule the email
        // path applies, or a lookup that lands a week after the list would open a second row
        // about the same ship.
        IntakeItem waiting = itemStore.oldestPendingParticulars(vessel.getId());
        IntakePayloads.VesselFields existing = waiting == null ? null : itemStore.read(waiting, IntakePayloads.VesselFields.class);
        if (existing != null) {
            itemStore.mergeInto(waiting, existing, IntakeRecords.matchNote(IntakeResolver.VesselMatch.LOOKUP_IMO), payload.vessel(), diff);
            itemStore.foldSources(item, waiting);
            IntakeItems.closeWithNote(item, IntakeItemStatus.ACCEPTED, IntakeItems.mergedInto(waiting.getId()));
            items.save(item);
        } else {
            item.setKind(IntakeItemKind.VESSEL_FIELDS);
            item.setVesselId(vessel.getId());
            item.setSubjectLabel(Text.truncate(vessel.getName(), 255));
            item.setPayload(itemStore.write(new IntakePayloads.VesselFields(
                    vessel.getId(), vessel.getName(),
                    IntakeRecords.matchNote(IntakeResolver.VesselMatch.LOOKUP_IMO), payload.vessel(),
                    diff.conflicts(), diff.filled())));
            items.save(item);
        }

        // Her position, now that there is a hull to file it against. An add, and the half of
        // the email that goes stale — the particulars can wait for a reviewer, "where is she
        // open" cannot. Filed whether or not the question was merged.
        records.recordPosition(vessel, payload.vessel(), arrivals.arrivalOf(item.getParsedEmail()));
        return true;
    }
}
