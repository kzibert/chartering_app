package com.chartering.service.parser;

import com.chartering.audit.ChangeContext;
import com.chartering.model.*;
import com.chartering.repository.*;
import com.chartering.service.VesselService;
import com.chartering.service.lookup.VesselLookupService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A person answering an item on the Intake queue: accepting or rejecting what a parse proposed,
 * and every answer that writes to a vessel, a cargo or a company from the review screens.
 *
 * <p>Split out of {@link IntakeService}, which still decides what an arrival means and files it.
 * What is here happens after a person has looked: the same writers, the same change sets, and the
 * same decisions remembered for next time.
 */
@Service
@RequiredArgsConstructor
public class IntakeReview {

    private final IntakeItemRepository items;
    private final CargoRepository cargoes;
    private final VesselRepository vessels;
    private final IntakeItemSourceRepository itemSources;
    private final IntakeFieldDecisionRepository decisions;
    private final IntakeVesselAliasRepository aliases;
    private final VesselPositionRepository positions;
    private final IntakePasteService paste;
    private final VesselLookupService lookups;
    private final VesselService vesselService;
    private final IntakeArrivals arrivals;
    private final IntakeRecords records;
    private final IntakeItems itemStore;

    // ------------------------------------------------------------------ resolving items

    /**
     * What a person decided about one item.
     *
     * <p>Every kind has a "do it", a "do the other thing" and a "neither", because on two of
     * the three the second option also writes: keeping a cargo separate creates it, and
     * linking a new vessel to an existing hull files the position against that hull. Calling
     * either of those a rejection would be a lie in the history — the only real rejection is
     * DISCARD, which is what "the model read this wrong" looks like.
     */
    public enum Action {
        /** Create the vessel / write the ticked fields / merge into the candidate. */
        ACCEPT,
        /** Link the position to a vessel already on file, or keep the cargo as its own row. */
        ALTERNATIVE,
        /** Write nothing. The reading was wrong. */
        DISCARD
    }

    /** What resolving one item did, in the words the screen shows back. */
    public record Resolution(IntakeItem item, String summary) {
    }

    /**
     * Answer one item.
     *
     * <p>Loads it here rather than taking an entity, and it has to: {@code open-in-view} is
     * off, so an item fetched in a controller would arrive detached and every change made to
     * it would be dropped without a word.
     */
    @Transactional
    public Resolution resolve(Long id, Action action, List<String> fields,
                              Map<String, String> corrections,
                              Long vesselId, String note, String user) {
        IntakeItem item = items.findWithEmailById(id)
                .orElseThrow(() -> new com.chartering.exception.ResourceNotFoundException(
                        "Intake item", id));
        if (item.getStatus() != IntakeItemStatus.PENDING) {
            throw new IllegalArgumentException("This item has already been answered.");
        }
        ChangeContext.describe("Intake: " + item.getKind() + " " + action);

        String summary = switch (item.getKind()) {
            case NEW_VESSEL -> resolveNewVessel(item, action, vesselId, user);
            case VESSEL_FIELDS -> resolveVesselFields(item, action, fields,
                    corrections == null ? Map.of() : corrections, user);
            case CARGO_MERGE -> resolveCargoMerge(item, action);
            case COMPANY_DETAILS -> resolveCompanyDetails(item, action);
        };

        item.setStatus(action == Action.DISCARD ? IntakeItemStatus.REJECTED : IntakeItemStatus.ACCEPTED);
        item.setResolvedAt(OffsetDateTime.now());
        item.setResolvedBy(user);
        item.setResolutionNote(note == null || note.isBlank() ? summary : note.strip());
        return new Resolution(item, summary);
    }

    private String resolveNewVessel(IntakeItem item, Action action, Long vesselId, String user) {
        IntakePayloads.NewVessel payload = itemStore.require(item, IntakePayloads.NewVessel.class);
        if (action == Action.DISCARD) return "Discarded; no vessel created.";

        Arrival arrival = arrivals.arrivalOf(item.getParsedEmail());
        Vessel vessel;
        String summary;
        if (action == Action.ALTERNATIVE) {
            if (vesselId == null) {
                throw new IllegalArgumentException(
                        "Choose the vessel this position belongs to, or create a new one.");
            }
            vessel = vessels.findById(vesselId).orElseThrow(() ->
                    new com.chartering.exception.ResourceNotFoundException("Vessel", vesselId));
            // The name the email used is a name this hull answers to, and it is the name a
            // later list will use again. Filing it now is what stops the next circular
            // raising the identical item - which is the whole reason ex-names exist.
            records.rememberExName(vessel, payload.vessel().name(), vessel.getName());
            VesselFieldDiff.Result diff = VesselFieldDiff.compare(vessel, payload.vessel());
            summary = "Linked to " + vessel.getName()
                    + (diff.hasConflicts()
                    ? "; " + diff.conflicts().size() + " field(s) differ and were left alone"
                    : "");
        } else {
            vessel = records.createVessel(payload.vessel());
            summary = "Created " + vessel.getName() + " and filed her position.";
        }

        // Whichever answer it was, this firm's name for her is now settled. The ex-name above
        // cannot carry it where the name the email used is the one she already has - which is
        // every PHANTOM, the case that made this necessary.
        summary += rememberAlias(item, vessel, payload.vessel().name(),
                action == Action.ALTERNATIVE ? IntakeVesselAlias.LINKED : IntakeVesselAlias.CREATED,
                user);

        records.recordPosition(vessel, payload.vessel(), arrival);
        item.setVesselId(vessel.getId());
        return summary;
    }

    private String resolveVesselFields(IntakeItem item, Action action, List<String> fields,
                                       Map<String, String> corrections, String user) {
        IntakePayloads.VesselFields payload = itemStore.require(item, IntakePayloads.VesselFields.class);
        Vessel vessel = payload.vesselId() == null ? null
                : vessels.findById(payload.vesselId()).orElse(null);

        if (action == Action.DISCARD) {
            // Every row that was on screen has now been answered "the record is right", and
            // that answer is what stops tomorrow's copy of the same list asking it again.
            int settled = 0;
            if (vessel != null) {
                List<FieldDiff> rows = itemStore.shown(item, vessel, payload);
                settled = settle(item, vessel, fieldsOf(rows), reported(vessel, payload, rows),
                        IntakeFieldDecision.KEPT, Map.of(), Map.of(), user);
            }
            return "Kept what was on file; nothing changed."
                    + (settled > 0 ? " The same reading will not be raised again." : "");
        }
        if (vessel == null) {
            throw new com.chartering.exception.ResourceNotFoundException("Vessel", payload.vesselId());
        }

        if (action == Action.ALTERNATIVE) return separateVessel(item, payload, vessel, user);

        // What the screen showed: the comparison made now rather than the one stored when the
        // email arrived (see VesselFieldDiff.preview), less anything these senders have already
        // settled — so "accept all" cannot write a figure the screen was not offering.
        List<FieldDiff> onScreen = itemStore.shown(item, vessel, payload);
        // Read off before anything is written. Correcting her deadweight moves the size a
        // capacity's unit is judged against, so the same reading asked about afterwards could
        // canonicalise differently - and a decision stored under a value the email never
        // reported would never match it again.
        Map<String, String> reported = reported(vessel, payload, onScreen);
        // And what the record held, for the same reason: an accept moves the record off a value,
        // and that value arriving later from another broker is a pair the desk has weighed.
        Map<String, String> before = new LinkedHashMap<>();
        for (FieldDiff row : onScreen) {
            String was = VesselFieldDiff.currentValue(vessel, row.field());
            if (was != null) before.put(row.field(), was);
        }

        // An empty list means all of them, which is what the "Accept all" button sends. A
        // list that names nothing and meant nothing would be an accept that quietly did
        // nothing, so the UI never sends one.
        List<String> chosen = fields == null || fields.isEmpty()
                ? fieldsOf(onScreen)
                : fields;

        // Read into each field's own type before anything is written, so a value that cannot be
        // one is a sentence on the screen rather than half an accept. parseCorrection throws
        // with the field's own name in it.
        Map<String, Object> typed = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : corrections.entrySet()) {
            if (!chosen.contains(e.getKey())) continue;
            typed.put(e.getKey(), VesselFieldDiff.parseCorrection(e.getKey(), e.getValue()));
        }

        // A rename is the one accepted field that has a second effect: the name she is
        // losing is the name this database has been finding her under, and dropping it would
        // make every older position list unsearchable for her. She gains the corrected name
        // where there is one, and the email's otherwise.
        if (chosen.contains("name")) {
            Object corrected = typed.get("name");
            records.rememberExName(vessel, vessel.getName(), corrected != null ? (String) corrected
                    : payload.vessel() == null ? null : payload.vessel().name());
        }

        List<String> written =
                VesselFieldDiff.applySelected(vessel, payload.vessel(), chosen, typed);

        // Two answers leave the email as wrong tomorrow as it is today, and both are recorded:
        // a row left unticked, and a row the reviewer overrode. An accepted value needs no row
        // — the record now holds it, so tomorrow's list agrees with it.
        settle(item, vessel,
                fieldsOf(onScreen).stream().filter(f -> !chosen.contains(f)).toList(),
                reported, IntakeFieldDecision.KEPT, Map.of(), Map.of(), user);
        settle(item, vessel, typed.keySet(), reported, IntakeFieldDecision.CORRECTED, typed, before, user);
        // Accepting used to write no row, on the reasoning that tomorrow's list then agrees. It
        // does - and the next broker still carrying the old figure raised the same pair the
        // other way round, which is how CARLOW came to be asked seven times. The row is what
        // records that the desk moved away from that figure.
        settle(item, vessel,
                written.stream().filter(f -> !typed.containsKey(f)).toList(),
                reported, IntakeFieldDecision.ACCEPTED, Map.of(), before, user);

        if (written.isEmpty()) return "Nothing changed — the record already reads that way.";
        String summary = "Updated "
                + String.join(", ", written.stream().map(VesselFieldDiff::labelOf).toList())
                + " on " + vessel.getName() + ".";
        if (!typed.isEmpty()) {
            summary += " " + String.join(", ",
                    typed.keySet().stream().map(VesselFieldDiff::labelOf).toList())
                    + (typed.size() == 1 ? " was corrected by hand." : " were corrected by hand.");
        }
        return summary;
    }

    private static List<String> fieldsOf(List<FieldDiff> rows) {
        return rows.stream().map(FieldDiff::field).toList();
    }

    /**
     * What the email reported for each row, canonically: the value as it was compared, with no
     * unit on it. This is what a decision is stored under and what a later reading is tested
     * against, and it is never the printed string - two renderings of one figure would be two
     * declined values, neither recognising the other.
     */
    private static Map<String, String> reported(Vessel vessel, IntakePayloads.VesselFields payload,
                                                List<FieldDiff> rows) {
        Map<String, String> out = new LinkedHashMap<>();
        if (payload.vessel() == null) return out;
        for (FieldDiff row : rows) {
            String value = VesselFieldDiff.incomingValue(vessel, payload.vessel(), row.field());
            if (value != null) out.put(row.field(), value);
        }
        return out;
    }

    /**
     * Record that these values, from the firms that sent them, have been answered.
     *
     * <p>One row per field per sender. An item several brokers raised is one question and gets
     * one answer, so the answer covers all of them - but as separate rows, because each is a
     * statement about what that firm reported and any of them may later be the only one still
     * saying it.
     *
     * <p>Idempotent against what is already stored: re-answering the same value updates the
     * existing row rather than failing on the unique index, which is what the second copy of a
     * re-parsed email would otherwise do.
     *
     * @param typed    the corrected values, for the CORRECTED rows; empty otherwise
     * @param replaced what the record held before, for ACCEPTED and CORRECTED; empty for KEPT
     * @return how many decisions were written or refreshed
     */
    private int settle(IntakeItem item, Vessel vessel, Collection<String> fields,
                       Map<String, String> reported, String decision,
                       Map<String, Object> typed, Map<String, String> replaced, String user) {
        if (fields.isEmpty()) return 0;
        List<Company> senders = arrivals.sendersOf(item);
        List<IntakeFieldDecision> existing = decisions.forVessel(vessel.getId());

        int written = 0;
        for (String field : fields) {
            String value = reported.get(field);
            // Nothing to recognise it by next time. A field the email did not actually report
            // cannot have been declined, so there is no row to write.
            if (value == null) continue;
            for (Company sender : senders) {
                Long who = sender == null ? null : sender.getId();
                IntakeFieldDecision row = existing.stream()
                        .filter(d -> d.getField().equals(field) && value.equals(d.getValueText()))
                        .filter(d -> Objects.equals(who,
                                d.getReportedByCompany() == null ? null : d.getReportedByCompany().getId()))
                        .findFirst()
                        .orElseGet(IntakeFieldDecision::new);
                row.setVesselId(vessel.getId());
                row.setField(field);
                row.setReportedByCompany(sender);
                row.setValueText(value);
                row.setDecision(decision);
                row.setCorrectedTo(VesselFieldDiff.canonical(typed.get(field)));
                row.setReplacedValue(replaced.get(field));
                row.setIntakeItemId(item.getId());
                row.setDecidedAt(OffsetDateTime.now());
                row.setDecidedBy(user);
                decisions.save(row);
                written++;
            }
        }
        return written;
    }

    /**
     * Record which hull this item's senders mean by the name their email used.
     *
     * <p><b>Why {@code vessel_ex_names} cannot carry it.</b> A former name is a fact about the
     * ship - she used to be called that, it is true for everyone, and it is what lets any
     * broker's list find her. Two hulls here are called PHANTOM and neither carries an IMO, so
     * the name tier finds two rows and refuses to choose; the name the email used is the one
     * she already has, so linking had nothing to file, and filing it anyway would have said
     * something false about the other PHANTOM as well. What settles it is whose list it is.
     *
     * <p>Nothing is recorded where the sync could not put the address to a firm: an alias with
     * nobody behind it is a claim about the name itself, and that is the arbitrary pick the
     * resolver exists to refuse.
     *
     * @return a sentence for the resolution note, or "" when there was nothing to record
     */
    private String rememberAlias(IntakeItem item, Vessel vessel, String nameAsWritten,
                                 String source, String user) {
        String name = Extraction.text(nameAsWritten);
        if (name == null || vessel.getId() == null) return "";
        String key = IntakeVesselAlias.key(name);

        List<String> firms = new ArrayList<>();
        for (Company sender : arrivals.sendersOf(item)) {
            if (sender == null) continue;
            IntakeVesselAlias alias = aliases.find(sender.getId(), key)
                    .orElseGet(IntakeVesselAlias::new);
            // Replaced rather than added to: an owner sells a ship and takes the name to the
            // next one, and this firm's later statement is the one to act on.
            alias.setVesselId(vessel.getId());
            alias.setReportedByCompany(sender);
            alias.setName(name);
            alias.setNameKey(key);
            alias.setSource(source);
            alias.setCreatedAt(OffsetDateTime.now());
            alias.setCreatedBy(user);
            aliases.save(alias);
            if (!firms.contains(sender.getName())) firms.add(sender.getName());
        }
        if (firms.isEmpty()) return "";
        return " \"" + name + "\" from " + String.join(", ", firms)
                + " will be read as this ship from now on.";
    }

    /**
     * She is not that ship: create the hull the email describes, and move the reading to her.
     *
     * <p><b>The answer this screen was missing.</b> Matching is exact - IMO, then current
     * name, then a former name - and exact is not the same as right: a name is re-used when
     * an owner scraps a ship and gives it to the next one, and a former-name hit is right for
     * a reason nobody can see from the row. The screen already shows the particulars side by
     * side precisely so a person can notice that they describe two different vessels, and
     * until now the only answers to noticing were to accept figures onto the wrong hull or to
     * discard the reading entirely. Both lose the ship the email was actually about.
     *
     * <p><b>What happens to the position already filed against the matched hull.</b> By the
     * time this item exists the parse has recorded her position there, because where a ship
     * is open is the perishable half and does not wait for a review. That reading was never
     * about that vessel, so it comes off Open Fleet - as {@code WITHDRAWN}, not deleted.
     * Positions are append-only and a hull's history is worth more than a tidy table; the
     * status says the reading was pulled, the row still says who reported what and when, and
     * "why did she show open Marmara last week" stays answerable.
     *
     * <p>Only what this email put there. A row an earlier circular created and this one
     * merely re-confirmed belongs to that earlier reading, and taking it down would be
     * correcting somebody else's record on the strength of this one.
     */
    private String separateVessel(IntakeItem item, IntakePayloads.VesselFields payload,
                                  Vessel matched, String user) {
        Arrival arrival = arrivals.arrivalOf(item.getParsedEmail());

        int withdrawn = 0;
        for (VesselPosition p : positions.findByVesselIdOrderByReportedAtDesc(matched.getId())) {
            // Only what this arrival put there — a row an earlier circular created and this one
            // merely re-confirmed belongs to that earlier reading. Asked of both doors, because
            // by now a reading may have come off a board rather than out of the mail.
            if (p.getStatus() == PositionStatus.LIVE
                    && (arrival.is(p.getSourceMailMessage()) || arrival.is(p.getSourceFeedItem()))) {
                p.setStatus(PositionStatus.WITHDRAWN);
                withdrawn++;
            }
        }

        Vessel created = records.createVessel(payload.vessel());
        records.recordPosition(created, payload.vessel(), arrival);
        item.setVesselId(created.getId());
        // These senders were describing this hull all along, whatever the name matched. Without
        // it the next copy of the same list matches the wrong ship again and asks again.
        rememberAlias(item, created, payload.vessel().name(), IntakeVesselAlias.CREATED, user);

        return "Created " + created.getName() + " as a separate vessel and filed the position "
                + "on her" + (withdrawn > 0
                ? "; the reading this email put on " + matched.getName() + " was withdrawn."
                : ". Nothing was taken off " + matched.getName() + " - this email had added "
                  + "no live position there.");
    }

    private String resolveCargoMerge(IntakeItem item, Action action) {
        IntakePayloads.CargoMerge payload = itemStore.require(item, IntakePayloads.CargoMerge.class);
        // Every arrival that asked it, newest first. The payload is the newest reading, so the
        // newest arrival is the one a separate cargo is created from; the others go onto
        // whichever cargo the answer names, so none of the brokers who sent it goes missing.
        List<Arrival> arrivals = this.arrivals.arrivalsOf(item);
        Arrival arrival = arrivals.get(0);
        ResolvedCargo resolved = records.resolve(payload.cargo());

        if (action == Action.DISCARD) return "Discarded; no cargo written.";

        if (action == Action.ALTERNATIVE) {
            Cargo cargo = records.createCargo(resolved, arrival);
            for (Arrival a : arrivals) {
                records.addSource(cargo, a, "Kept separate from cargo #" + payload.candidateId());
            }
            item.setCargoId(cargo.getId());
            return "Kept as a separate cargo.";
        }

        Cargo existing = cargoes.findById(payload.candidateId()).orElseThrow(() ->
                new com.chartering.exception.ResourceNotFoundException("Cargo", payload.candidateId()));
        return records.mergeCargoMerge(existing, resolved, arrivals, null);
    }

    /**
     * The only answer to a company question that goes through {@link #resolve}.
     *
     * <p>Accepting one writes a firm, its people and its addresses from a form the reviewer has
     * edited, which is a request body rather than a list of field names — so it has its own
     * endpoint and its own method, {@link #acceptCompanyDetails}. What is left here is the
     * refusal, and the refusal is the half that needed saying: the fingerprint in the payload is
     * what stops the same signature asking again next Monday.
     */
    private String resolveCompanyDetails(IntakeItem item, Action action) {
        if (action != Action.DISCARD) {
            throw new IllegalArgumentException(
                    "Answer a company question by reviewing its details, not by accepting it "
                            + "whole — the screen sends what you ticked.");
        }
        return "Discarded; the firm was left as it is. This signature will not be raised again "
                + "unless it changes.";
    }

    /**
     * Accept a company question as the reviewer left it.
     *
     * <p><b>Delegates to {@link IntakePasteService#acceptCompany}</b>, which is the same call the
     * paste modal makes, because the decision is the same decision: a signature is a lead sheet,
     * a firm on file changes only where it was ticked, everything else only adds, and nothing
     * arrives flagged main or for circulation. Two implementations of that would be two ideas of
     * what a signature is allowed to overwrite, and the one nobody was looking at would be the
     * one that overwrote a city somebody had typed.
     *
     * <p>Its own transaction and its own change-set name, the split {@link #applyLookup} makes:
     * "who this firm is" and "what the parser read out of a circular" are two origins, and the
     * History tab is worth being able to tell them apart.
     */
    @Transactional
    public com.chartering.dto.IntakePasteCompanyResponse acceptCompanyDetails(
            Long id, com.chartering.dto.IntakePasteCompanyRequest req, String user) {
        IntakeItem item = items.findWithEmailById(id).orElseThrow(() ->
                new com.chartering.exception.ResourceNotFoundException("Intake item", id));
        if (item.getStatus() != IntakeItemStatus.PENDING) {
            throw new IllegalArgumentException("This item has already been answered.");
        }
        if (item.getKind() != IntakeItemKind.COMPANY_DETAILS) {
            throw new IllegalArgumentException("That item is not a question about a company.");
        }

        var applied = paste.acceptCompany(req);
        ChangeContext.describe("Intake: company details from " + arrivals.arrivalOf(item.getParsedEmail()).label());

        item.setCompanyId(applied.companyId());
        item.setStatus(IntakeItemStatus.ACCEPTED);
        item.setResolvedAt(OffsetDateTime.now());
        item.setResolvedBy(user);
        String summary = applied.created()
                ? "Created " + applied.companyName() + " with " + applied.peopleAdded()
                        + " person(s) and " + applied.contactsAdded() + " address(es)."
                : "Updated " + applied.companyName() + ": " + applied.companyFieldsUpdated()
                        + " field(s), " + applied.peopleAdded() + " person(s) added, "
                        + applied.contactsAdded() + " address(es) added.";
        item.setResolutionNote(summary);
        // The paste screen's own answer, passed straight back: the card that sent this renders
        // "created X, 2 people added, 1 address already on file" out of it, and a second shape
        // would be a second wording of the same event on two screens.
        return applied;
    }

    // ------------------------------------------------------------------ the outside source

    /**
     * Write the ticked figures from a lookup onto the hull this item is about.
     *
     * <p>Its own call rather than part of {@link #resolve}, and that is the provenance: this
     * runs in its own transaction with its own change-set name, so the vessel's History tab
     * can say which values came off the web and which came out of the mail. One combined
     * accept would save a click and lose the distinction the whole feature exists to make.
     *
     * @param vesselId needed only on a {@code NEW_VESSEL} item, where no record exists until
     *                 the item has been accepted; ignored when the item already names a hull
     */
    @Transactional
    public List<String> applyLookup(Long itemId, List<String> fields, Long vesselId) {
        IntakeItem item = items.findWithEmailById(itemId).orElseThrow(() ->
                new com.chartering.exception.ResourceNotFoundException("Intake item", itemId));

        Long target = item.getVesselId() != null ? item.getVesselId() : vesselId;
        if (target == null) {
            throw new IllegalArgumentException(
                    "There is no vessel to write to yet — create her or link her to one on "
                            + "file first, then take the figures from the lookup.");
        }
        VesselLookup row = lookups.forItem(itemId).orElseThrow(() ->
                new IllegalArgumentException("Nothing has been looked up for this item."));

        List<String> written = lookups.applyToVessel(target, row, fields);
        if (item.getVesselId() == null) item.setVesselId(target);
        return written;
    }

    /**
     * Attach the company that sent the email to the hull it was about.
     *
     * <p>The ordinary case is a position list from a broker who is not the owner on file, and
     * that the broker works this hull is worth keeping — it is who to ring about her. The
     * capacity is the caller's to choose rather than assumed: {@code owner} displaces the
     * owner on the record, the two broker roles sit alongside it, and getting that wrong
     * would quietly reassign a ship.
     *
     * <p>Delegates to the vessel's own rule so a company appears once per hull, and so the
     * Intake tab and the vessel screen cannot drift into two different notions of what a link
     * is.
     */
    @Transactional
    public void linkSenderCompany(Long itemId, String role, Long companyId, String notes) {
        IntakeItem item = items.findWithEmailById(itemId).orElseThrow(() ->
                new com.chartering.exception.ResourceNotFoundException("Intake item", itemId));
        if (item.getVesselId() == null) {
            throw new IllegalArgumentException(
                    "There is no vessel to attach a company to yet — create her or link her to "
                            + "one on file first.");
        }
        Company sender = chooseSender(item, itemId, companyId);
        if (sender == null) {
            throw new IllegalArgumentException(
                    "The sender of that email is not linked to a company. Link it on the "
                            + "Mailbox tab first, and the address will be recognised from then on.");
        }
        ChangeContext.describe("Intake: linked %s to the vessel as %s"
                .formatted(sender.getName(), role));
        vesselService.setLink(item.getVesselId(), sender.getId(), role, notes);
    }

    /**
     * Which of the item's senders to attach.
     *
     * <p>Checked against the item's own arrivals rather than taken on trust. This endpoint
     * records what an email is evidence of — that this firm was writing about this hull — and
     * a company id that appears on none of them is not that. Attaching an unrelated firm is a
     * decision about the ship and belongs on her own record, where every link is in view.
     */
    private Company chooseSender(IntakeItem item, Long itemId, Long companyId) {
        if (companyId == null) return arrivals.arrivalOf(item.getParsedEmail()).company();
        return itemSources.forItem(itemId).stream()
                .map(IntakeItemSource::getReportedByCompany)
                .filter(Objects::nonNull)
                .filter(c -> c.getId().equals(companyId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "That company did not send any of the emails behind this item. Attach it "
                                + "on the vessel's own record instead."));
    }
}
