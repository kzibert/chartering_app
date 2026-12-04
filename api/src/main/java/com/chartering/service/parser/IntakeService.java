package com.chartering.service.parser;

import com.chartering.audit.ChangeContext;
import com.chartering.model.*;
import com.chartering.repository.*;
import com.chartering.service.CargoService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Turning one read email into rows — and into the questions it could not answer.
 *
 * <p><b>Mail is no longer the only door.</b> A board post — ship.gr's Open Cargoes and Open
 * Ships pages are circulars the same firms paste by hand — arrives as the same text and is read
 * by the same model, so everything below works on an {@link Arrival} rather than on a
 * {@code MailMessage}. What differs is where "who told us" comes from: an envelope the mail sync
 * has already matched against the contacts table, or the signature block at the foot of the
 * post. Nothing downstream of that distinction has to know which.
 *
 * <p><b>The whole feature's judgement lives in one distinction.</b> A parse may write, on its
 * own, anything that only <em>adds</em>: a position for a hull already on file, a cargo
 * nothing else looks like, a particular filling a column that was empty. It may not write
 * anything that <em>changes</em> what a person put there: a deadweight that disagrees, a
 * hull nobody has heard of, a cargo that looks like one already in hand. Those three stop and
 * become {@link IntakeItem}s.
 *
 * <p>The line is drawn at what a wrong reading costs, not at how confident the model is. An
 * invented position is superseded by tomorrow's list and deleted in one click; an invented
 * deadweight sits in the vessel record looking like something a broker checked, and every
 * match run afterwards is quietly wrong. Confidence would have been the tempting rule and it
 * is the wrong one: the model is most confident on the circular formats it saw most of,
 * which is not the same as being right about this hull.
 *
 * <p><b>Nothing here is audited, and that is deliberate.</b> {@code VesselPosition} is
 * outside {@code AuditedEntities} for exactly the reason that applies here at scale — one
 * circular is eighty positions, and logging them would record a machine copying an email into
 * a table. What a person does on the Intake tab <em>is</em> audited, because accepting a
 * conflict writes to {@code Vessel} and {@code Cargo}, both of which are on the whitelist.
 * The change set is named, so a merge reads in the history as one event rather than as nine
 * unexplained field edits.
 */
@Service
@RequiredArgsConstructor
public class IntakeService {

    private final IntakeItemRepository items;
    private final CargoSourceRepository cargoSources;
    private final CargoRepository cargoes;
    private final VesselFieldReportRepository fieldReports;
    private final IntakeResolver resolver;
    private final CompanyStyleIntake styles;
    private final com.chartering.service.SettingsService settingsService;
    private final IntakeArrivals arrivals;
    private final IntakeRecords records;
    private final IntakeItems itemStore;

    /** Why a placeholder slot was closed without a person looking at it. */
    static final String PLACEHOLDER_CLOSED =
            "Placeholder name — not a ship yet. Closed automatically.";

    /** Why a particulars question was closed with nothing left on it. */
    static final String NOTHING_LEFT =
            "Nothing left to decide — every row was settled by earlier answers. Closed automatically.";

    /** What one email produced, for the parse row and the sweep's log line. */
    public record ApplyOutcome(int positionsApplied, int cargoesApplied, int itemsRaised) {
    }

    // ------------------------------------------------------------------ applying

    /**
     * Apply one reading.
     *
     * <p>Runs inside the sweep's transaction, so a parse either lands whole or not at all —
     * a circular that produced forty positions and then hit a constraint on the forty-first
     * must not leave forty orphans behind and no record of having been read.
     */
    @Transactional
    public ApplyOutcome apply(ParsedEmail parsed, Extraction extraction) {
        // The signature block, read before anything else is filed, because a post off a board
        // has no other way of saying who is talking - and on a mailed circular it is the
        // question the fourth kind of review item asks. Costs no model call: CompanyStyleReader
        // reads shapes, not prose.
        CompanyStyleIntake.Reading signature = styles.read(arrivals.textOf(parsed), extraction);
        Arrival arrival = arrivals.arrivalOf(parsed, signature);
        // Names the transaction's whole change set, so the gap fills a circular writes read
        // in the History tab as one event with a cause rather than as scattered edits. The
        // importer uses it the same way for the same reason.
        ChangeContext.describe((arrival.isMail() ? "Read from mail: " : "Read from the web: ")
                + arrival.label());

        int positionsApplied = 0;
        int cargoesApplied = 0;
        int itemsRaised = 0;

        for (Extraction.ExtractedVessel v : extraction.vesselsOrEmpty()) {
            if (!v.isUsable()) continue;
            if (unnominated(v)) continue;
            VesselOutcome outcome = applyVessel(parsed, arrival, v);
            positionsApplied += outcome.positionApplied() ? 1 : 0;
            itemsRaised += outcome.itemsRaised();
        }

        for (Extraction.ExtractedCargo c : extraction.cargoesOrEmpty()) {
            if (!c.isUsable()) continue;
            CargoOutcome outcome = applyCargo(parsed, arrival, c);
            cargoesApplied += outcome.cargoApplied() ? 1 : 0;
            itemsRaised += outcome.itemsRaised();
        }

        if (raiseCompanyDetails(parsed, arrival, signature)) itemsRaised++;

        return new ApplyOutcome(positionsApplied, cargoesApplied, itemsRaised);
    }

    /**
     * A slot a charterer has not filled yet, rather than a ship.
     *
     * <p>"TBN" is a berth on a fixture, not a hull: nothing has been nominated, so there is no
     * position to file and no particular to disagree about. Skipped before anything is raised
     * or recorded, so the vessel never reaches the queue, the reports or the positions.
     *
     * <p>The IMO is what keeps this from being over-broad. Some legacy hulls here are literally
     * named TBN or "TBC PROGRESS"; once one carries an IMO it is a real ship and goes through
     * as any other. Without the exemption every broker's TBN line would be filed against that
     * one row, which is the failure the placeholder rule is there to stop.
     *
     * <p>Not {@link Extraction.ExtractedVessel#isUsable()}, which the paste screen shares and
     * which has no business knowing what a placeholder is.
     */
    static boolean unnominated(Extraction.ExtractedVessel v) {
        return IntakeResolver.isPlaceholderName(Extraction.text(v.name()))
                && IntakeResolver.normaliseImo(v.imo()) == null;
    }

    private record VesselOutcome(boolean positionApplied, int itemsRaised) {
    }

    private record CargoOutcome(boolean cargoApplied, int itemsRaised) {
    }

    /**
     * One vessel paragraph: her position, and whatever it says about her.
     *
     * <p>Matched by IMO, then by name (current or former), then not at all — see
     * {@link IntakeResolver#resolveVessel}. On a match the position is filed immediately,
     * because where she is open is the perishable half and is what the desk is waiting for;
     * a disagreement about her particulars is raised alongside it and can wait, since a
     * deadweight that has been wrong since Tuesday is not more wrong by Thursday.
     */
    private VesselOutcome applyVessel(ParsedEmail parsed, Arrival arrival,
                                      Extraction.ExtractedVessel v) {
        Long reporter = IntakeArrivals.companyIdOf(arrival);
        IntakeResolver.ResolvedVessel match = resolver.resolveVessel(v, reporter);
        if (!match.found()) {
            return new VesselOutcome(false, raiseNewVessel(parsed, arrival, v) ? 1 : 0);
        }

        Vessel vessel = match.vessel();
        // Before the comparison, and whatever it finds: the history is worth most where the
        // record is right, since three firms repeating what is on file is what makes a fourth
        // firm's figure a minor question rather than a correction.
        recordReports(vessel, v, arrival, parsed);
        VesselFieldDiff.Result diff = VesselFieldDiff.compare(vessel, v);
        // What this firm has already been told about is not a question any more. Asked before
        // the item is raised rather than when it is opened, so the queue's count is the number
        // of questions actually waiting.
        List<Long> askedBy = Collections.singletonList(reporter);
        VesselFieldDiff.Result asking = itemStore.withoutSettled(vessel, v, diff, askedBy);
        int raised = 0;
        if (asking.hasConflicts()) {
            VesselFieldDiff.Result weighed = new VesselFieldDiff.Result(
                    itemStore.weigh(vessel, v, asking.conflicts(), askedBy), asking.filled());
            if (raiseVesselFields(parsed, arrival, vessel, match.how(), v, weighed)) raised = 1;
        }
        boolean applied = records.recordPosition(vessel, v, arrival);
        return new VesselOutcome(applied, raised);
    }

    /**
     * Keep what this arrival said about every particular it reported — agreeing or not.
     *
     * <p>One row per hull, field, firm and value; a repeat moves its last-seen date and count
     * rather than adding a row, so a daily list costs nothing after its first morning. The same
     * arrival read twice (a re-parse) is not a second hearing and is not counted again.
     */
    private void recordReports(Vessel vessel, Extraction.ExtractedVessel reading, Arrival arrival,
                               ParsedEmail parsed) {
        if (vessel.getId() == null) return;
        Map<String, String> values = VesselFieldDiff.reportedValues(vessel, reading);
        if (values.isEmpty()) return;
        Company who = arrival.company();
        Long whoId = who == null ? null : who.getId();
        OffsetDateTime at = arrival.reportedAt() != null ? arrival.reportedAt() : OffsetDateTime.now();

        List<VesselFieldReport> known = fieldReports.forVessel(vessel.getId());
        for (Map.Entry<String, String> e : values.entrySet()) {
            VesselFieldReport row = known.stream()
                    .filter(r -> r.getField().equals(e.getKey()))
                    .filter(r -> Objects.equals(r.companyId(), whoId))
                    .filter(r -> r.getValueText().equals(e.getValue()))
                    .findFirst().orElse(null);
            if (row == null) {
                row = new VesselFieldReport();
                row.setVesselId(vessel.getId());
                row.setField(e.getKey());
                row.setReportedByCompany(who);
                row.setValueText(e.getValue());
                row.setFirstSeenAt(at);
                row.setLastSeenAt(at);
                row.setLastParsedEmailId(parsed.getId());
                fieldReports.save(row);
                continue;
            }
            if (Objects.equals(row.getLastParsedEmailId(), parsed.getId())) continue;
            row.setTimesSeen(row.getTimesSeen() + 1);
            if (row.getLastSeenAt() == null || at.isAfter(row.getLastSeenAt())) row.setLastSeenAt(at);
            if (row.getFirstSeenAt() == null || at.isBefore(row.getFirstSeenAt())) row.setFirstSeenAt(at);
            row.setLastParsedEmailId(parsed.getId());
        }
    }

    /**
     * One cargo: created outright, or proposed as a merge into one already in hand.
     *
     * <p>Every cargo that lands — merged or new — gets a {@link CargoSource} row, which is
     * what keeps "who else is working this" answerable after a merge has folded three emails
     * into one record.
     */
    private CargoOutcome applyCargo(ParsedEmail parsed, Arrival arrival,
                                    Extraction.ExtractedCargo c) {
        ResolvedCargo resolved = records.resolve(c);

        // This very arrival, read again. Asked first, and of every cargo the arrival is already a
        // source of, whatever its status now. Asking only the recognised-on-arrival statuses (below)
        // missed a cargo this email made and that has since been fixed, failed or withdrawn, and the
        // re-read then made a second cargo with this email as its only source. The sender anchor is
        // not needed here: only whether anything agrees is asked. A second cargo in the same email
        // differs on commodity or load point, so it is not taken for the first and is still created.
        if (CargoMatcher.findDuplicate(resolved, cargoesFromArrival(arrival), Set.of()).isPresent()) {
            return new CargoOutcome(false, 0);
        }

        List<Cargo> candidates = cargoes.findDuplicateCandidates(CargoService.RECOGNISED_ON_ARRIVAL_STATUSES);
        Optional<CargoMatcher.Candidate> duplicate =
                CargoMatcher.findDuplicate(resolved, candidates, sourcedBy(arrival));

        if (duplicate.isPresent()) {
            CargoMatcher.Candidate candidate = duplicate.get();
            if (candidate.certain()) {
                mergeOnArrival(candidate, resolved, arrival);
                return new CargoOutcome(false, 0);
            }
            return new CargoOutcome(false,
                    raiseCargoMerge(parsed, arrival, resolved, candidate) ? 1 : 0);
        }

        Cargo cargo = records.createCargo(resolved, arrival);
        records.addSource(cargo, arrival, null);
        return new CargoOutcome(true, 0);
    }

    /**
     * The cargoes this arrival is already a source of, of any status — the re-read guard in
     * {@link #applyCargo}.
     */
    private List<Cargo> cargoesFromArrival(Arrival arrival) {
        if (arrival.message() != null) return cargoSources.cargoesFromMailMessage(arrival.message().getId());
        if (arrival.post() != null) return cargoSources.cargoesFromFeedItem(arrival.post().getId());
        return List.of();
    }

    /**
     * The cargoes whoever sent this has already told us about — the sender anchor.
     *
     * <p>By firm where the sync or the signature placed one, by address where it could not: an
     * unplaced sender writing every morning is still one correspondent, and his re-sent enquiry
     * is no more a question than a placed one's.
     */
    private Set<Long> sourcedBy(Arrival arrival) {
        if (arrival.company() != null) return cargoSources.cargoIdsReportedBy(arrival.company().getId());
        if (arrival.fromAddress() != null) return cargoSources.cargoIdsReportedFrom(arrival.fromAddress());
        return Set.of();
    }

    /**
     * Fold a certain duplicate in without asking — gap-fill only, and say so on the source.
     *
     * <p>What makes this safe where a probable merge is not: it never overwrites (the second
     * broker's figures are no truer than the first's, so a disagreement stays where it is), and
     * the arrival stays on the cargo as a source with the anchors that decided it written on the
     * row. Nothing is destroyed; what would have been a second row on the Cargoes tab is a second
     * line in the cargo's sources instead, readable in full from its drawer.
     */
    private void mergeOnArrival(CargoMatcher.Candidate candidate, ResolvedCargo resolved,
                                Arrival arrival) {
        Cargo existing = candidate.cargo();
        CargoFieldDiff.merge(existing, resolved, true);
        records.addSource(existing, arrival, IntakeRecords.truncateNote("Merged on arrival: "
                + String.join("; ", candidate.reasons())));
    }

    // ------------------------------------------------------------------ raising items

    /**
     * Raise an item, unless the same question is already waiting.
     *
     * <p>Suppression is not tidiness, it is what keeps the queue readable: a disagreement
     * nobody has answered arrives again with every morning's list, and thirty copies of one
     * question is a queue that stops being opened. The incoming reading is compared against
     * the pending one, so a genuinely new disagreement still gets through — what is
     * suppressed is the same email said twice, not a second opinion.
     *
     * @return whether an item was actually created
     */
    private boolean raiseNewVessel(ParsedEmail parsed, Arrival arrival,
                                   Extraction.ExtractedVessel v) {
        String name = Extraction.text(v.name());
        if (!items.pendingNewVessel(name).isEmpty()) return false;
        // The discard memory. A name the reviewer turned down as a ship to create is not asked
        // again every morning it appears on a list. Six months, not forever: an owner does name
        // a ship after one that was once a placeholder or a one-off, and a stale "no" should
        // stop mattering eventually.
        if (!items.rejectedNewVesselSince(name, OffsetDateTime.now().minusDays(180)).isEmpty()) {
            return false;
        }

        String searchedBy = IntakeResolver.normaliseImo(v.imo()) != null
                ? "IMO " + IntakeResolver.normaliseImo(v.imo()) + " and the name \"" + name + "\""
                : "the name \"" + name + "\"";
        IntakePayloads.NewVessel payload =
                new IntakePayloads.NewVessel(v, searchedBy, resolver.suggest(v));
        itemStore.addSource(itemStore.save(parsed, IntakeItemKind.NEW_VESSEL, null, null, name, payload),
                parsed, arrival);
        return true;
    }

    /**
     * Raise the question about this hull — or add this email to the one already asking it.
     *
     * <p><b>One pending question per vessel, however many emails raise it.</b> The question is
     * about a ship rather than about an email: a broker re-sends his list on Monday and again
     * on Wednesday, two brokers carry the same hull, and every arrival used to produce its own
     * row. The queue then showed one vessel three times and answering one left the others
     * sitting there, still asking.
     *
     * <p>Exact suppression was the old answer and it was too brittle to be one. It compared the
     * two sets of disagreements literally, so FOX came back twice over a single reworded word —
     * "GENERAL-DRY CARGO VESSEL / DOUBLE SKIN/BOX" against "GENERAL-DRY CARGO VESSEL", every
     * other figure identical. Loosening the comparison would not have helped: those two strings
     * genuinely differ, and so will the next pair. The fix is not a better test for "the same
     * question" but recognising that it was always one question.
     *
     * <p><b>The newest reading wins the figures, and every arrival is kept.</b> Merging takes
     * the union by field with this email's value where both speak, because the later list is
     * the later statement and that is what a desk would act on. Nothing is lost by it: each
     * source stays readable in full from the item, which is where a reviewer settles a
     * disagreement between two brokers — by reading what each of them actually wrote, rather
     * than by trusting a column that picked one.
     *
     * <p>Only pending items merge. An answered question is history, and an email disagreeing
     * again afterwards is a new question about a record that has since been decided.
     */
    private boolean raiseVesselFields(ParsedEmail parsed, Arrival arrival, Vessel vessel,
                                      IntakeResolver.VesselMatch how,
                                      Extraction.ExtractedVessel v,
                                      VesselFieldDiff.Result diff) {
        for (IntakeItem pending : items.pendingForVessel(IntakeItemKind.VESSEL_FIELDS, vessel.getId())) {
            IntakePayloads.VesselFields existing =
                    itemStore.read(pending, IntakePayloads.VesselFields.class);
            if (existing == null) continue;
            itemStore.mergeInto(pending, existing, IntakeRecords.matchNote(how), v, diff);
            itemStore.addSource(pending, parsed, arrival);
            // Not a new question, so the sweep's "raised" count does not grow. The email is on
            // the item and the reviewer will see it; the queue is no longer than it was.
            return false;
        }
        IntakePayloads.VesselFields payload = new IntakePayloads.VesselFields(
                vessel.getId(), vessel.getName(), IntakeRecords.matchNote(how), v,
                diff.conflicts(), diff.filled());
        IntakeItem item = itemStore.save(parsed, IntakeItemKind.VESSEL_FIELDS, vessel.getId(), null,
                vessel.getName(), payload);
        // Every row a rounding, a decided value or a figure the market contradicts: kept, and
        // off the queue. See VesselReviewPolicy.
        item.setMinor(VesselReviewPolicy.allMinor(diff.conflicts()));
        itemStore.addSource(item, parsed, arrival);
        // Minor or not it is an item, and "raised" is what the parse log counts.
        return true;
    }

    private boolean raiseCargoMerge(ParsedEmail parsed, Arrival arrival, ResolvedCargo resolved,
                                    CargoMatcher.Candidate candidate) {
        Cargo existing = candidate.cargo();
        CargoFieldDiff.Result preview = CargoFieldDiff.merge(existing, resolved, false);
        IntakePayloads.CargoMerge payload = new IntakePayloads.CargoMerge(
                resolved.parsed(), existing.getId(), describe(existing),
                candidate.reasons(), preview.filled(), preview.differing());
        // One question per cargo, however many brokers raise it - the vessel rule. The newest
        // reading is the one shown and the one a merge fills from; every arrival stays on the
        // item and goes onto the cargo as a source whichever way it is answered.
        // Minor from the start. A probable duplicate is answered from the cargo it is stacked on
        // (its drawer lists these), so it does not hold up the Needs review count; the reweigh
        // pass merges it by itself the moment the anchors say it is the same cargo.
        for (IntakeItem pending : items.pendingCargoMerge(existing.getId())) {
            pending.setPayload(itemStore.write(payload));
            pending.setMinor(true);
            items.save(pending);
            itemStore.addSource(pending, parsed, arrival);
            return false;
        }
        IntakeItem raised = itemStore.save(parsed, IntakeItemKind.CARGO_MERGE, null, existing.getId(),
                Extraction.text(resolved.parsed().commodity()), payload);
        raised.setMinor(true);
        items.save(raised);
        itemStore.addSource(raised, parsed, arrival);
        return true;
    }

    /**
     * The firm that signed it, where the record and the signature do not agree.
     *
     * <p><b>Raised from mail as well as from a board, deliberately.</b> The signature at the
     * foot of a mailed circular is the same document as the one on a board post and goes stale
     * the same way; reading one and not the other would mean a firm's details being kept current
     * only while they happened to post publicly. What makes that affordable is that silence is
     * the normal answer — see {@link CompanyStyleIntake}: a firm whose record already holds
     * everything the block says raises nothing, which after the first answer is every regular
     * correspondent for ever.
     *
     * <p><b>Our own mail signs with our own block, and is skipped.</b> The sweep reads the Sent
     * folder as well as the inbox — the same reason {@code cargo_sources} filters the desk's own
     * addresses out of "who told us about this cargo" — and a queue asking whether to create the
     * firm you work for is a queue with an obvious bug in it.
     *
     * <p><b>A rejected reading is not asked again.</b> The other kinds can re-raise on new
     * figures because figures are what they are about; a signature is about a firm, and "do not
     * file these details" would be worthless if the same broker's next list undid it. The
     * fingerprint is what a discard suppresses, so only a signature that has genuinely moved
     * comes back.
     */
    private boolean raiseCompanyDetails(ParsedEmail parsed, Arrival arrival,
                                        CompanyStyleIntake.Reading signature) {
        if (isOurs(arrival, signature)) return false;
        IntakePayloads.CompanyDetails payload = styles.question(signature).orElse(null);
        if (payload == null) return false;
        String name = payload.draft().company().getName();

        // One pending question per firm. A broker signs every list he sends, so without this the
        // queue would carry a row per circular per firm - the failure the vessel rule prevents,
        // at ten times the rate. The newest reading wins, as it does there: the later block is
        // the later statement, and every arrival stays readable from the item.
        List<IntakeItem> pending = payload.companyId() != null
                ? items.pendingForCompany(payload.companyId())
                : items.pendingNewCompany(name);
        if (!pending.isEmpty()) {
            IntakeItem open = pending.get(0);
            // Aggregated rather than replaced: every person and address any of the firm's mail
            // has carried, compared again on the whole - and minor again or not on the whole.
            IntakePayloads.CompanyDetails merged =
                    styles.aggregate(itemStore.read(open, IntakePayloads.CompanyDetails.class), payload);
            open.setPayload(itemStore.write(merged));
            open.setMinor(merged.isMinor());
            items.save(open);
            itemStore.addSource(open, parsed, arrival);
            return false;
        }

        if (items.countRejectedWithStyle(payload.styleHash()) > 0) return false;

        IntakeItem item = itemStore.save(parsed, IntakeItemKind.COMPANY_DETAILS, null, null, name, payload);
        item.setCompanyId(payload.companyId());
        // A moved website or a new mobile waits on the firm's own record and the Minor updates
        // sub-tab; a new name or email address is a question for the queue.
        item.setMinor(payload.isMinor());
        itemStore.addSource(item, parsed, arrival);
        return true;
    }

    /**
     * Whether this circular is one of ours.
     *
     * <p>Every address in the block is tested, not only the envelope's: a reply of ours carries
     * the desk's whole signature, and it is the block rather than the From line that would
     * otherwise be proposed as a new company. The list is {@code app_settings}' "My email
     * addresses", the same one the cargo sources screen filters on.
     */
    private boolean isOurs(Arrival arrival, CompanyStyleIntake.Reading signature) {
        Set<String> own = settingsService.ownAddresses();
        if (own.isEmpty()) return false;
        if (com.chartering.service.SettingsService.isOwn(arrival.fromAddress(), own)) return true;
        if (signature == null || signature.style() == null) return false;
        return signature.style().contacts().stream()
                .filter(c -> "email".equals(c.kind()))
                .anyMatch(c -> com.chartering.service.SettingsService.isOwn(c.value(), own));
    }

    // ------------------------------------------------------------------ writing rows

    // ------------------------------------------------------------------ internals

    /** The same fields disagreeing about the same values — the question already asked. */

    private static String describe(Cargo c) {
        StringBuilder sb = new StringBuilder(c.getCommodity());
        if (c.getQuantity() != null) {
            sb.append(", ").append(c.getQuantity().stripTrailingZeros().toPlainString())
                    .append(' ').append(c.getQuantityUnit());
        }
        if (c.getLoadPortText() != null) sb.append(" from ").append(c.getLoadPortText());
        else if (c.getLoadPort() != null) sb.append(" from ").append(c.getLoadPort().getName());
        // The question reads differently about a cargo already turned down: merging is then
        // how the repeat stays off the desk, and the reviewer should know that is what it is.
        if (c.getStatus() == CargoStatus.NOT_WORKABLE) sb.append(" (marked not workable)");
        return sb.toString();
    }

    /**
     * Numbers the tab's header prints. {@code pending} is the queue alone — what "Needs review"
     * means — and {@code minor} the questions kept for the record on their own sub-tab. Minor
     * company details are in neither: they are a mark on the firm's record, not a queue item
     * (see {@link IntakeItemRepository#countPendingMinorUpdates}).
     */
    public record Counts(long pending, long minor, long accepted, long rejected) {
    }

    @Transactional(readOnly = true)
    public Counts counts() {
        return new Counts(
                items.countByStatusAndMinor(IntakeItemStatus.PENDING, false),
                items.countPendingMinorUpdates(),
                items.countByStatus(IntakeItemStatus.ACCEPTED),
                items.countByStatus(IntakeItemStatus.REJECTED));
    }
}
