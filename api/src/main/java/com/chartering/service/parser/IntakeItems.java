package com.chartering.service.parser;

import com.chartering.model.*;
import com.chartering.repository.*;
import com.chartering.service.Text;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The review items themselves: saving one with its JSON payload, the arrivals kept on it, closing
 * and merging the questions still waiting, and which rows of a particulars question a person has
 * yet to decide. Split out of {@link IntakeService}, which still decides what an arrival means and
 * is the only thing that raises an item.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class IntakeItems {

    private final IntakeItemRepository items;
    private final IntakeItemSourceRepository itemSources;
    private final IntakeFieldDecisionRepository decisions;
    private final VesselFieldReportRepository fieldReports;
    private final ObjectMapper json;
    private final IntakeArrivals arrivals;

    /**
     * The same disagreements, less the ones this firm has already been told about.
     *
     * <p><b>The repeat this exists to stop.</b> A broker re-sends his position list every
     * morning. Where his reading of a hull differs from the record the reviewer answers it —
     * and the next morning the identical email raises the identical question, because the
     * answer was written on the item and the item was closed. ANGORA asked about JELENA's bale
     * four days running; nothing recorded that this value, from this firm, about this field,
     * had been looked at and turned down.
     *
     * <p>Scoped to the correspondent, which is the judgement in it: that one broker is wrong
     * about her bale says nothing about the next one, and a second firm reporting the same
     * figure is a second opinion nobody here has weighed. Compared through
     * {@link VesselFieldDiff#reportsValue} rather than as text, so a figure the same broker
     * rounds differently on Wednesday is still the one settled on Tuesday.
     *
     * @param askedBy the firms the rows would be attributed to; a null among them is the
     *                sender the sync could not place, which is a value here and not a wildcard
     */
    VesselFieldDiff.Result withoutSettled(Vessel vessel, Extraction.ExtractedVessel reading,
                                          VesselFieldDiff.Result diff, Collection<Long> askedBy) {
        if (!diff.hasConflicts() || vessel.getId() == null) return diff;
        List<IntakeFieldDecision> settled = decisions.forVessel(vessel.getId());
        if (settled.isEmpty()) return diff;

        List<FieldDiff> asking = new ArrayList<>();
        for (FieldDiff row : diff.conflicts()) {
            if (!isSettled(settled, vessel, reading, row.field(), askedBy)) asking.add(row);
        }
        return new VesselFieldDiff.Result(List.copyOf(asking), diff.filled());
    }

    static boolean isSettled(List<IntakeFieldDecision> settled, Vessel vessel,
                                     Extraction.ExtractedVessel reading, String field,
                                     Collection<Long> askedBy) {
        for (IntakeFieldDecision d : settled) {
            if (!d.getField().equals(field)) continue;
            Long who = d.getReportedByCompany() == null ? null : d.getReportedByCompany().getId();
            if (!askedBy.contains(who)) continue;
            if (VesselFieldDiff.reportsValue(vessel, reading, field, d.getValueText())) return true;
        }
        return false;
    }

    /**
     * The rows, weighed against what the desk has decided and what the market has said — see
     * {@link VesselReviewPolicy}. Nothing is dropped here; a row comes back asked or minor.
     */
    List<FieldDiff> weigh(Vessel vessel, Extraction.ExtractedVessel reading, List<FieldDiff> rows,
                          Collection<Long> senders) {
        if (rows.isEmpty() || vessel.getId() == null) return rows;
        Map<String, String> incoming = VesselFieldDiff.reportedValues(vessel, reading);
        Map<String, String> record = new java.util.HashMap<>();
        for (FieldDiff row : rows) record.put(row.field(), VesselFieldDiff.currentValue(vessel, row.field()));
        return VesselReviewPolicy.weigh(rows, senders, decisions.forVessel(vessel.getId()),
                fieldReports.forVessel(vessel.getId()), incoming, record, OffsetDateTime.now());
    }

    /**
     * Give every email behind one item to another, as sources of that item.
     *
     * <p>The sources of the old item are kept — its history is still what it was — and the
     * emails are added to the new one, which is what makes both originals readable from the
     * question that is still open.
     */
    void foldSources(IntakeItem from, IntakeItem into) {
        List<ParsedEmail> emails = new ArrayList<>();
        if (from.getParsedEmail() != null) emails.add(from.getParsedEmail());
        for (IntakeItemSource source : itemSources.forItem(from.getId())) {
            if (source.getParsedEmail() != null && !emails.contains(source.getParsedEmail())) {
                emails.add(source.getParsedEmail());
            }
        }
        for (ParsedEmail parsedEmail : emails) addSource(into, parsedEmail, arrivals.arrivalOf(parsedEmail));
    }

    /**
     * Close an item the system, not a person, has finished with.
     *
     * <p>{@code resolvedBy} is left null: nobody answered it, and a name would read in the
     * History as a decision somebody made. The note carries what closed it.
     */
    static void closeWithNote(IntakeItem item, IntakeItemStatus status, String note) {
        item.setStatus(status);
        item.setResolvedAt(OffsetDateTime.now());
        item.setResolvedBy(null);
        item.setResolutionNote(note);
    }

    static String mergedInto(Long itemId) {
        return "Merged into the waiting question about this vessel (#" + itemId + ")";
    }

    /**
     * Fold a fresh reading into the question already waiting.
     *
     * <p>Union by field with the newer email's value where the two speak about the same one.
     * The vessel paragraph is replaced wholesale for the same reason — accepting the item
     * writes from it, and a half-old half-new paragraph would write figures no single email
     * ever stated.
     */
    void mergeInto(IntakeItem pending, IntakePayloads.VesselFields existing,
                           String matchedBy, Extraction.ExtractedVessel v,
                           VesselFieldDiff.Result diff) {
        Map<String, FieldDiff> byField = new LinkedHashMap<>();
        // A stored row for a field no longer compared (the vessel type was, until the column
        // became a list of categories) is dropped rather than carried into the merged question.
        Map<String, String> compared = VesselFieldDiff.fields();
        for (FieldDiff d : existing.diffs()) {
            if (compared.containsKey(d.field())) byField.put(d.field(), d);
        }
        for (FieldDiff d : diff.conflicts()) byField.put(d.field(), d);

        List<String> filled = new ArrayList<>(existing.filled() == null
                ? List.of() : existing.filled());
        for (String f : diff.filled()) if (!filled.contains(f)) filled.add(f);

        pending.setPayload(write(new IntakePayloads.VesselFields(
                existing.vesselId(), existing.vesselName(), matchedBy, v,
                List.copyOf(byField.values()), List.copyOf(filled))));
        // Recomputed on the union: one significant row from a new arrival puts a minor item
        // back on the queue, which is the point of it being a flag rather than a status.
        pending.setMinor(VesselReviewPolicy.allMinor(List.copyOf(byField.values())));
        items.save(pending);
    }

    /**
     * The oldest particulars question still waiting about this hull, or null.
     *
     * <p>Oldest rather than newest, so every fold in the queue lands on the same row: the one
     * that has been on the Intake tab longest, which is the one a reviewer already has open in
     * their head.
     */
    IntakeItem oldestPendingParticulars(Long vesselId) {
        List<IntakeItem> waiting = items.pendingForVessel(IntakeItemKind.VESSEL_FIELDS, vesselId);
        return waiting.isEmpty() ? null : waiting.get(waiting.size() - 1);
    }

    /**
     * Record that this email raised the item too.
     *
     * <p>Guarded because re-parsing a message must not double up its sources — the same rule
     * the unique index states, checked here so it reads as "already counted" rather than as a
     * constraint violation and a 500.
     */
    void addSource(IntakeItem item, ParsedEmail parsed, Arrival arrival) {
        if (itemSources.existsByIntakeItemIdAndParsedEmailId(item.getId(), parsed.getId())) return;
        IntakeItemSource source = new IntakeItemSource();
        source.setIntakeItem(item);
        source.setParsedEmail(parsed);
        source.setMailMessage(arrival.message());
        source.setFeedItem(arrival.post());
        source.setReportedByCompany(arrival.company());
        source.setReportedAt(arrival.reportedAt());
        itemSources.save(source);
    }

    IntakeItem save(ParsedEmail parsed, IntakeItemKind kind, Long vesselId, Long cargoId,
                            String label, Object payload) {
        IntakeItem item = new IntakeItem();
        item.setParsedEmail(parsed);
        item.setKind(kind);
        item.setVesselId(vesselId);
        item.setCargoId(cargoId);
        item.setSubjectLabel(Text.truncate(label, 255));
        item.setPayload(write(payload));
        return items.save(item);
    }

    String write(Object payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Could not write the review item: " + e.getMessage(), e);
        }
    }

    /**
     * Read a payload back, tolerating one written by an older build.
     *
     * <p>Null rather than an exception, so a shape that has moved costs one unreadable item
     * on a screen rather than a 500 on the list that holds it. {@link #require} is the
     * version used where the payload is about to be acted on and its absence is fatal.
     */
    <T> T read(IntakeItem item, Class<T> type) {
        try {
            return json.readValue(item.getPayload(), type);
        } catch (Exception e) {
            log.warn("Intake item {} has an unreadable payload: {}", item.getId(), e.getMessage());
            return null;
        }
    }

    <T> T require(IntakeItem item, Class<T> type) {
        T payload = read(item, type);
        if (payload == null) {
            throw new IllegalArgumentException(
                    "This item was raised by an older version and can no longer be applied. "
                            + "Discard it and re-parse the email.");
        }
        return payload;
    }

    /**
     * The rows the reviewer was actually looking at.
     *
     * <p>The stored rows are the comparison made the day the email arrived, under that day's
     * rules; the screen re-asks against the record as it stands and drops what these senders
     * have already settled. An accept has to be answering that same list, or "accept all" would
     * write a figure the screen never offered.
     */
    List<FieldDiff> shown(IntakeItem item, Vessel vessel, IntakePayloads.VesselFields payload) {
        if (payload.vessel() == null) return payload.diffs() == null ? List.of() : payload.diffs();
        List<Long> senders = arrivals.senderIdsOf(item);
        return weigh(vessel, payload.vessel(), withoutSettled(vessel, payload.vessel(),
                VesselFieldDiff.preview(vessel, payload.vessel()), senders).conflicts(), senders);
    }
}
