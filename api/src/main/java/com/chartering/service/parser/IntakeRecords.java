package com.chartering.service.parser;

import com.chartering.model.*;
import com.chartering.repository.*;
import com.chartering.service.QuantityTolerance;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Writing to the desk's records: vessel positions, vessels and their former names, and cargoes
 * with their sources. Split out of {@link IntakeService}, which still decides what an arrival
 * means.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class IntakeRecords {

    private final CargoSourceRepository cargoSources;
    private final CargoRepository cargoes;
    private final VesselRepository vessels;
    private final VesselExNameRepository exNames;
    private final VesselPositionRepository positions;
    private final IntakeResolver resolver;

    /**
     * File a position — or recognise that we have already been told this.
     *
     * <p><b>The re-confirmation rule.</b> A broker's list arrives every morning and most of
     * it is yesterday's list again. Inserting a row each time would be defensible — it is a
     * fresh statement — but it makes a hull's history a record of Mondays rather than of
     * openings, and "she has opened in the Adriatic five times this year" stops meaning
     * anything. So an identical reading from the same reporter, against a row still LIVE,
     * moves that row's {@code reportedAt} forward instead of twinning it: nothing about the
     * position changed, only when we last heard it, which is precisely what that column
     * means to Open Fleet's staleness. Anything that differs by so much as a date is a new
     * row and supersedes the reporter's previous one, which is the existing rule and is left
     * alone.
     *
     * <p>Superseding is scoped to the same reporter, here as everywhere: when GN says she is
     * open Adriatic and Interscan says the Aegean, both are what we were told.
     *
     * <p><b>"Previous" means earlier-dated.</b> The sweep reads newest first, so after a backlog
     * an older email from a broker is read after a newer one from that same broker. Its reading is
     * not a later statement, so it must not displace the newer one on Open Fleet. A reading
     * therefore supersedes only the reporter's LIVE rows reported at or before its own date (a row
     * with no date counts as older, and an equal date is replaced, so a re-read of the same email
     * replaces its own earlier reading). If the reporter already has a LIVE row reported after this
     * arrival, the arrival is still recorded, as a SUPERSEDED row so that it reads as history
     * ("she was said to be open X"), and the newer row is left LIVE.
     *
     * @return whether a LIVE row was written, which is whether Open Fleet changed. A history-only
     *         row is false: the parse's positions-applied count means positions that landed there.
     */
    boolean recordPosition(Vessel vessel, Extraction.ExtractedVessel v, Arrival arrival) {
        Port openPort = resolver.resolvePort(v.openPort());
        TradeArea openArea = resolver.resolveArea(v.openArea(), v.openPort(), openPort);
        LocalDate openFrom = IntakeResolver.date(v.openFrom());
        LocalDate openTo = IntakeResolver.date(v.openTo());
        Company reporter = arrival.company();
        OffsetDateTime reportedAt = arrival.reportedAt();

        List<VesselPosition> existing = positions.findByVesselIdOrderByReportedAtDesc(vessel.getId());
        Optional<VesselPosition> reconfirmed = existing.stream()
                .filter(p -> p.getStatus() == PositionStatus.LIVE)
                .filter(p -> sameReporter(p, reporter))
                .filter(p -> sameReading(p, openPort, openArea, openFrom, openTo, v))
                .findFirst();
        if (reconfirmed.isPresent()) {
            VesselPosition p = reconfirmed.get();
            // Only ever forward. A circular read out of a week-old email must not drag a
            // fresher reading of the same position backwards and make it look stale.
            if (p.getReportedAt() == null || p.getReportedAt().isBefore(reportedAt)) {
                p.setReportedAt(reportedAt);
                p.setSourceMailMessage(arrival.message());
                p.setSourceFeedItem(arrival.post());
                p.setFromMail(arrival.isMail());
            }
            return false;
        }

        boolean newerOnFile = false;
        for (VesselPosition p : existing) {
            if (p.getStatus() != PositionStatus.LIVE || !sameReporter(p, reporter)) continue;
            // A row this reading is older than is the newer statement, and stays live. Only rows at
            // or before this reading's date are what it replaces.
            if (reportedAfter(p, reportedAt)) newerOnFile = true;
            else p.setStatus(PositionStatus.SUPERSEDED);
        }

        VesselPosition p = new VesselPosition();
        p.setVessel(vessel);
        // An older reading that arrives late is kept on her record as history, not as the position.
        p.setStatus(newerOnFile ? PositionStatus.SUPERSEDED : PositionStatus.LIVE);
        p.setOpenPort(openPort);
        p.setOpenPortText(Extraction.text(v.openPort()));
        p.setOpenArea(openArea);
        p.setOpenFrom(openFrom);
        p.setOpenTo(openTo);
        p.setOpenText(Extraction.text(v.openText()));
        p.setLastCargo(Extraction.text(v.lastCargo()));
        p.setCargoPreferences(Extraction.text(v.cargoPreferences()));
        p.setReportedByCompany(reporter);
        p.setReportedByPerson(arrival.person());
        p.setSourceMailMessage(arrival.message());
        p.setSourceFeedItem(arrival.post());
        p.setFromMail(arrival.isMail());
        p.setReportedAt(reportedAt);
        p.setNotes(Extraction.text(v.notes()));
        positions.save(p);
        return !newerOnFile;
    }

    static String truncateNote(String s) {
        return s.length() <= 1000 ? s : s.substring(0, 1000);
    }

    /**
     * The merge an ACCEPT makes, shared by the answer and by the reweigh pass: gap-fill from the
     * reading, and every arrival onto the cargo as a source. Nothing is overwritten, so a
     * disagreement between two brokers stays where it was; the sources carry the rest.
     */
    String mergeCargoMerge(Cargo existing, ResolvedCargo resolved, List<Arrival> arrivals,
                                   String sourceNote) {
        CargoFieldDiff.Result merged = CargoFieldDiff.merge(existing, resolved, true);
        for (Arrival a : arrivals) addSource(existing, a, sourceNote);
        return merged.filled().isEmpty()
                ? "Merged; the cargo already held everything this email said."
                : "Merged, filling " + merged.filled().size() + " empty field(s).";
    }

    /**
     * A vessel out of a circular.
     *
     * <p>Built by gap-filling a blank record, which writes every particular the email gave
     * and nothing it did not — the same pass the matched case uses, so a created hull and an
     * updated one cannot end up reading a field two different ways.
     *
     * <p>Not confirmed and not legacy. {@code confirmed} means somebody reached the owner and
     * checked; {@code legacy} means carried over from the old database. A ship read out of an
     * email this morning is neither, and claiming either would put her in filters she has no
     * business being in.
     */
    Vessel createVessel(Extraction.ExtractedVessel v) {
        Vessel vessel = new Vessel();
        vessel.setName(Extraction.text(v.name()));
        VesselFieldDiff.compare(vessel, v);
        // A category, never the circular's own description: see VesselTypes. Null when the
        // wording names none, which the vessel form shows as a type still to be chosen.
        vessel.setVesselType(com.chartering.service.VesselTypes.canonical(v.vesselType()));
        vessel.setNotes(Extraction.text(v.notes()));
        return vessels.save(vessel);
    }

    /**
     * File a name she used to carry.
     *
     * <p><b>The name she is keeping has to be passed in, and that is the whole of the bug this
     * signature exists to prevent.</b> There are two callers and they mean opposite things by
     * "her name". Linking a position to a hull on file records the name the <em>email</em>
     * used, and the thing not worth recording is a name identical to the one she already has.
     * Accepting a rename records the name she <em>is losing</em>, and the thing not worth
     * recording is a name identical to the one she is gaining. The guard used to read
     * {@code vessel.getName()} either way, so the rename caller — which passes exactly that —
     * compared the value against itself and returned every single time. FWN SOLIDE became
     * LADY VIOLETTA with the rename in the change log and no former name anywhere, and the
     * next circular calling her FWN SOLIDE would have found nothing.
     *
     * @param name   the name to file
     * @param keeping the name she will carry afterwards; filing is skipped when they are the
     *                same, because a former name identical to the current one answers nothing
     */
    void rememberExName(Vessel vessel, String name, String keeping) {
        String trimmed = Extraction.text(name);
        if (trimmed == null) return;
        String stays = Extraction.text(keeping);
        if (stays != null && trimmed.equalsIgnoreCase(stays)) return;
        if (exNames.existsByVesselIdAndNameIgnoreCase(vessel.getId(), trimmed)) return;
        VesselExName ex = new VesselExName();
        ex.setVessel(vessel);
        ex.setName(trimmed);
        ex.setSource(VesselExName.SOURCE_MAIL);
        exNames.save(ex);
    }

    Cargo createCargo(ResolvedCargo r, Arrival arrival) {
        Extraction.ExtractedCargo p = r.parsed();
        Cargo c = new Cargo();
        // Every free-text column fitted to its length, for the reason Extraction.text(s, max)
        // gives: one long line from a broker must not cost the whole reading.
        c.setCommodity(Extraction.text(p.commodity(), 120));
        c.setStatus(CargoStatus.OPEN);
        c.setStowageFactor(p.stowageFactor());

        c.setQuantity(p.quantity());
        String unit = Extraction.text(p.quantityUnit());
        if (unit != null) c.setQuantityUnit(unit);
        c.setQuantityTolerance(Extraction.text(p.quantityTolerance(), 30));
        applyQuantityRange(c, p);

        c.setLoadPort(r.loadPort());
        c.setLoadPortText(Extraction.text(p.loadPort(), 160));
        c.setLoadArea(r.loadArea());
        c.setDischargePort(r.dischargePort());
        c.setDischargePortText(Extraction.text(p.dischargePort(), 160));
        c.setDischargeArea(r.dischargeArea());

        c.setLaycanFrom(r.laycanFrom());
        c.setLaycanTo(r.laycanTo());
        c.setLaycanText(Extraction.text(p.laycanText(), 80));

        c.setMaxDraft(p.maxDraft());
        c.setMinDwt(p.minDwt());
        c.setMaxDwt(p.maxDwt());
        c.setMaxAgeYears(p.maxAgeYears() == null ? null : p.maxAgeYears().shortValue());
        c.setRequiresGeared(p.requiresGeared());
        c.setRequiresGrainFitted(p.requiresGrainFitted());
        c.setRequiresImoFitted(p.requiresImoFitted());

        c.setFreightIdea(Extraction.text(p.freightIdea(), 120));
        c.setCommission(Extraction.text(p.commission(), 60));
        c.setTerms(Extraction.text(p.terms(), 200));
        c.setLoadRate(Extraction.text(p.loadRate(), 60));
        c.setDischargeRate(Extraction.text(p.dischargeRate(), 60));

        c.setChartererCompany(r.charterer());
        // The sender is the broker this cargo reached us through. Out of the mail that is the
        // envelope, which the sync already matched against the contacts table and which beats
        // any reading of the prose below it; off a board there is no envelope, so it is the
        // signature block, matched the same way the paste screen matches one. Null where
        // nothing on file carries identity evidence for the firm — which is the question the
        // COMPANY_DETAILS item raised beside this cargo exists to close.
        c.setBrokerCompany(arrival.company());
        c.setBrokerPerson(arrival.person());

        c.setSourceKind(arrival.kind());
        c.setSourceMailMessage(arrival.message());
        c.setSourceFeedItem(arrival.post());
        c.setReceivedAt(arrival.reportedAt());
        c.setNotes(noteFor(p, r));
        return cargoes.save(c);
    }

    /**
     * The charterer's name when it named nobody this application has a row for.
     *
     * <p>Kept as words rather than dropped or turned into a company. The importer's rule
     * applies: an unrecognised name is a lead, and creating a company from one line of a
     * broker's email is how a companies table fills with spelling variants of four firms.
     */
    static String noteFor(Extraction.ExtractedCargo p, ResolvedCargo r) {
        List<String> lines = new ArrayList<>();
        String note = Extraction.text(p.notes());
        if (note != null) lines.add(note);
        String charterer = Extraction.text(p.charterer());
        if (charterer != null && r.charterer() == null) {
            lines.add("Charterer as written: " + charterer);
        }
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    void applyQuantityRange(Cargo c, Extraction.ExtractedCargo p) {
        if (p.quantityMin() != null || p.quantityMax() != null) {
            c.setQuantityMin(p.quantityMin());
            c.setQuantityMax(p.quantityMax());
            return;
        }
        // Same rule as the form: a percentage is arithmetic, MOLOO is not, and a guessed
        // five per cent would exclude ships that fit with nothing on screen ever saying so.
        Optional<QuantityTolerance.Range> range =
                QuantityTolerance.rangeOf(p.quantity(), Extraction.text(p.quantityTolerance()));
        c.setQuantityMin(range.map(QuantityTolerance.Range::min).orElse(null));
        c.setQuantityMax(range.map(QuantityTolerance.Range::max).orElse(null));
    }

    /**
     * Record that this arrival told us about this cargo.
     *
     * <p>Guarded against a second row for the same arrival, whichever door it came in through:
     * re-parsing a message, or a board re-listing a post under the same entry, must read as
     * "already counted" rather than as a duplicate broker on the cargo's own drawer.
     */
    void addSource(Cargo cargo, Arrival arrival, String note) {
        if (cargo.getId() != null && alreadySourced(cargo, arrival)) return;
        CargoSource source = new CargoSource();
        source.setCargo(cargo);
        source.setMailMessage(arrival.message());
        source.setFeedItem(arrival.post());
        source.setReportedByCompany(arrival.company());
        source.setReportedByPerson(arrival.person());
        source.setFromAddress(arrival.fromAddress());
        source.setReportedAt(arrival.reportedAt());
        source.setNotes(note);
        cargoSources.save(source);
    }

    boolean alreadySourced(Cargo cargo, Arrival arrival) {
        if (arrival.message() != null) {
            return cargoSources.existsByCargoIdAndMailMessageId(
                    cargo.getId(), arrival.message().getId());
        }
        return arrival.post() != null && cargoSources.existsByCargoIdAndFeedItemId(
                cargo.getId(), arrival.post().getId());
    }

    ResolvedCargo resolve(Extraction.ExtractedCargo c) {
        Port loadPort = resolver.resolvePort(c.loadPort());
        Port dischargePort = resolver.resolvePort(c.dischargePort());
        return new ResolvedCargo(c,
                loadPort,
                resolver.resolveArea(c.loadArea(), c.loadPort(), loadPort),
                dischargePort,
                resolver.resolveArea(c.dischargeArea(), c.dischargePort(), dischargePort),
                IntakeResolver.date(c.laycanFrom()),
                IntakeResolver.date(c.laycanTo()),
                resolver.resolveCompany(c.charterer()));
    }

    /**
     * Whether a row was reported after this reading. A row with no date is older than any reading,
     * so an undated row never blocks a dated one from superseding it.
     */
    static boolean reportedAfter(VesselPosition p, OffsetDateTime at) {
        return p.getReportedAt() != null && at != null && p.getReportedAt().isAfter(at);
    }

    static boolean sameReporter(VesselPosition p, Company reporter) {
        Long existing = p.getReportedByCompany() == null ? null : p.getReportedByCompany().getId();
        Long incoming = reporter == null ? null : reporter.getId();
        return Objects.equals(existing, incoming);
    }

    /** Identical in every field that says where and when she is free. */
    static boolean sameReading(VesselPosition p, Port openPort, TradeArea openArea,
                                       LocalDate openFrom, LocalDate openTo,
                                       Extraction.ExtractedVessel v) {
        return Objects.equals(idOf(p.getOpenPort()), idOf(openPort))
                && Objects.equals(idOf(p.getOpenArea()), idOf(openArea))
                && Objects.equals(p.getOpenFrom(), openFrom)
                && Objects.equals(p.getOpenTo(), openTo)
                && looseEquals(p.getOpenPortText(), v.openPort())
                && looseEquals(p.getOpenText(), v.openText());
    }

    static Long idOf(Port p) {
        return p == null ? null : p.getId();
    }

    static Long idOf(TradeArea a) {
        return a == null ? null : a.getId();
    }

    static boolean looseEquals(String a, String b) {
        String x = Extraction.text(a);
        String y = Extraction.text(b);
        if (x == null || y == null) return Objects.equals(x, y);
        return x.replaceAll("\\s+", " ").equalsIgnoreCase(y.replaceAll("\\s+", " "));
    }

    /**
     * How she was identified, as a code rather than a sentence.
     *
     * <p>The screen ranks these — an IMO match is near-certain, a former-name match is the
     * one worth a second look — and it cannot rank prose. It was prose first, which meant the
     * browser would have had to match on English to colour a tag.
     *
     * <p>Items raised before this change carry the sentence instead. The UI prints an
     * unrecognised value as it stands rather than dropping it, which is the whole reason the
     * payload is read leniently.
     */
    static String matchNote(IntakeResolver.VesselMatch how) {
        return how == IntakeResolver.VesselMatch.NONE ? null : how.name();
    }
}
