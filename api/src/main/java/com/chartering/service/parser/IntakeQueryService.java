package com.chartering.service.parser;

import com.chartering.config.MailboxProperties;
import com.chartering.config.ParserProperties;
import com.chartering.service.ModelEndpoint;
import com.chartering.dto.CargoSourceResponse;
import com.chartering.dto.IntakeItemResponse;
import com.chartering.dto.IntakeStatusResponse;
import com.chartering.dto.IntakeSuggestionResponse;
import com.chartering.dto.PageResponse;
import com.chartering.dto.ParsedEmailResponse;
import com.chartering.dto.WaitingArrivalResponse;
import com.chartering.exception.ResourceNotFoundException;
import com.chartering.mapper.DtoMapper;
import com.chartering.model.IntakeItem;
import com.chartering.model.IntakeItemKind;
import com.chartering.model.IntakeItemStatus;
import com.chartering.model.ParseStatus;
import com.chartering.model.ParsedEmail;
import com.chartering.repository.CargoSourceRepository;
import com.chartering.repository.IntakeItemRepository;
import com.chartering.repository.IntakeItemSourceRepository;
import com.chartering.repository.ParsedEmailRepository;
import com.chartering.repository.VesselExNameRepository;
import com.chartering.dto.VesselExNameResponse;
import com.chartering.dto.VesselLookupResponse;
import com.chartering.model.Vessel;
import com.chartering.model.VesselLookup;
import com.chartering.repository.VesselRepository;
import com.chartering.service.ParserSettings;
import com.chartering.service.SettingsService;
import com.chartering.service.lookup.LookupMatcher;
import com.chartering.service.lookup.VesselLookupService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Everything the Intake tab reads.
 *
 * <p>Split from {@link IntakeService}, which decides and writes. The two are one feature and
 * deliberately not one class: applying a parse is the part with the judgement in it and is
 * worth reading on its own, while this is a screen's worth of queries and DTO assembly. The
 * split is the same one {@code CirculationHistoryService} makes against the service that
 * sends.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class IntakeQueryService {

    private final ParserProperties props;
    private final ParserAvailability availability;
    private final MailboxProperties mailboxProps;
    private final ParserSettings settings;
    private final ParserSweepService sweeps;
    private final EmailParserClient client;
    private final IntakeItemRepository items;
    private final ParsedEmailRepository parsedEmails;
    private final com.chartering.repository.FeedItemRepository feedItems;
    private final com.chartering.repository.FeedSourceRepository sources;
    private final CargoSourceRepository cargoSources;
    private final SettingsService settingsService;
    private final IntakeService intake;
    private final IntakePasteService paste;
    private final VesselLookupService lookups;
    private final VesselRepository vessels;
    private final VesselExNameRepository exNames;
    private final IntakeItemSourceRepository itemSources;
    private final DtoMapper mapper;
    private final ObjectMapper json;
    private final IntakeItems itemStore;

    // ------------------------------------------------------------------ status

    /**
     * Whether the feature is here, and — when it is — how it is doing.
     *
     * <p>The one method that does not check the switch, for the reason
     * {@code AnalysisService#status} does not: it is what the UI asks before deciding whether
     * the tab exists, and a UI that could only find out by calling something else and reading
     * a 404 shows an error toast on every page load.
     *
     * <p>It does reach the model server, which makes it the slowest status endpoint in the
     * app — bounded by the connect timeout, which is short precisely because of this. The
     * alternative is a tab that says nothing about the one thing most likely to be wrong.
     */
    @Transactional(readOnly = true)
    public IntakeStatusResponse status() {
        if (!availability.isAvailable()) return IntakeStatusResponse.disabled();

        boolean reachable = client.isReachable();
        ParserSettings.Values values = settings.values();
        IntakeService.Counts counts = intake.counts();
        long unparsed = parsedEmails.countUnparsed(values.receivedSince(), values.receivedFloor());
        long unparsedPosts = feedItems.countUnparsedForIntake(values.receivedSince());
        long intakeSources = sources.findReadIntoIntake().stream()
                .filter(com.chartering.model.FeedSource::isEnabled).count();
        ParserSweepService.SweepReport last = sweeps.lastReport();

        // Each one is the next thing to do rather than an error, because every one of them is
        // an ordinary state of a feature being set up.
        List<String> warnings = new ArrayList<>();
        // The address this caller's reading goes to: the cloud one when they read with their own
        // key, else the office server. Asking the other would describe a server they do not use.
        boolean cloud = ParserRoute.current().cloud();
        ModelEndpoint endpoint = settings.activeEndpoint();
        if (!reachable) {
            // The docker command is a cure for the office server only. For the cloud the cure is
            // the key or the address, which is what the Settings tab is for.
            warnings.add(cloud
                    ? "The cloud model at " + endpoint.url() + " is not answering. Check your "
                        + "API key and the model's address on the Settings tab."
                    : "The model server at " + endpoint.url() + " is not answering. Start it "
                        + "with: docker compose -f serve/docker-compose.llamacpp.yml up -d "
                        + "(in the chartering-ml project).");
        }
        if (!mailboxProps.isEnabled()) {
            warnings.add("The mailbox is not being synced (IMAP_ENABLED), so no mail is "
                    + "arriving to read.");
        } else if (unparsed == 0 && parsedEmails.count() == 0) {
            warnings.add("No mail has been read yet — run a sync on the Mailbox tab, then "
                    + "press Parse now.");
        }
        if (intakeSources == 0) {
            // Not an error: reading the open boards is a thing to switch on, not a thing that
            // has broken. Said here because the Sources card is otherwise an empty box with no
            // explanation of what it would be for.
            warnings.add("No web sources are being read. ship.gr's Open Cargoes and Open Ships "
                    + "boards carry the same circulars this mailbox does — add them under "
                    + "Sources to have them read in too.");
        }
        if (values.sweepMaxAgeDays() > 0 && unparsed == 0
                && parsedEmails.countUnparsed(ParserSettings.NO_LIMIT_SINCE, ParserSettings.NO_LIMIT_SINCE) > 0) {
            // The one case where the counter reads zero and there is genuinely work: older
            // mail outside the window. Worth saying, because widening the window is the fix
            // and nothing else on the screen hints at it.
            warnings.add("Only mail from the last " + values.sweepMaxAgeDays()
                    + " days is read. There is older unread mail — widen the lookback on the "
                    + "Settings tab to reach it.");
        }
        if (!availability.runsTimers()) {
            // Only where there is no local model: the timers read with it, never with somebody's
            // key. Said here because an interval on the screen would otherwise look forgotten.
            warnings.add("This deployment reads mail only when you press Parse now — it reads "
                    + "with your own cloud key, so nothing runs on a timer.");
        } else if (values.sweepIntervalMinutes() == 0) {
            warnings.add("The timer is off. Mail is only read when you press Parse now.");
        }

        return new IntakeStatusResponse(
                true,
                reachable,
                endpoint.url(),
                reachable ? null : client.lastError(),
                sweeps.isRunning(),
                counts.pending(), counts.minor(), counts.accepted(), counts.rejected(),
                unparsed,
                unparsedPosts,
                intakeSources,
                parsedEmails.countByStatus(ParseStatus.PARSED),
                parsedEmails.countByStatus(ParseStatus.FAILED),
                values.sweepIntervalMinutes(),
                values.sweepBatchSize(),
                values.sweepMaxAgeDays(),
                sweeps.lastSweepAt(),
                sweeps.nextSweepAt(),
                last == null ? null : last.message(),
                warnings,
                cloud ? "CLOUD" : "LOCAL",
                availability.runsTimers());
    }

    // ------------------------------------------------------------------ the queue

    @Transactional(readOnly = true)
    public PageResponse<IntakeItemResponse> search(IntakeItemKind kind, IntakeItemStatus status,
                                                   Boolean minor, Pageable pageable) {
        requireEnabled();
        Specification<IntakeItem> spec = (root, query, cb) -> {
            List<Predicate> where = new ArrayList<>();
            if (kind != null) where.add(cb.equal(root.get("kind"), kind));
            if (status != null) where.add(cb.equal(root.get("status"), status));
            // A minor company question is not in the queue at all. It is a mark on the firm's own
            // record (CompanyResponse.correspondenceUpdate), answered there, so no list of pending
            // items shows it whatever minor filter asked. Other statuses are untouched: an
            // accepted or discarded one stays in history.
            where.add(cb.not(cb.and(cb.equal(root.get("status"), IntakeItemStatus.PENDING),
                    cb.equal(root.get("kind"), IntakeItemKind.COMPANY_DETAILS),
                    cb.isTrue(root.get("minor")))));
            // The queue and the "Minor updates" sub-tab are one table split on this flag; null
            // is both, which is what the answered and discarded views want - history is history.
            if (minor != null) where.add(cb.equal(root.get("minor"), minor));
            return where.isEmpty() ? null : cb.and(where.toArray(new Predicate[0]));
        };
        Page<IntakeItem> page = items.findAll(spec, pageable);
        return PageResponse.from(page.map(i -> toResponse(i, null)));
    }

    /**
     * One item, with whatever an outside source found about the hull.
     *
     * <p>The lookup rides on the detail call and not on the list: it carries every candidate
     * a search returned, and a page of twenty rows would be mostly that.
     */
    @Transactional(readOnly = true)
    public IntakeItemResponse get(Long id) {
        requireEnabled();
        IntakeItem item = load(id);
        // The detail call is the one that drops what these senders have already settled: it
        // costs a query per item and this is the screen that writes. See refreshed.
        JsonNode payload = refreshed(item, payloadOf(item), true);
        // Sources on the detail call only: the list row prints one line, and a join per row
        // would buy it nothing. Same rule the lookup and the shortlist follow.
        return mapper.toIntakeItemResponse(item, payload, summarise(item, payload),
                lookupFor(item), itemSources.forItem(id), suggestionsFor(payload));
    }

    /**
     * The company question waiting about one firm, whole, for its own record to offer.
     *
     * <p>Minor or not: the record is where a minor question is meant to be answered, and a major
     * one is no less answerable there. Asked of the pending items rather than of the minor ones,
     * so the button and the queue can never disagree about whether something is waiting.
     */
    @Transactional(readOnly = true)
    public java.util.Optional<IntakeItemResponse> pendingForCompany(Long companyId) {
        requireEnabled();
        return items.pendingForCompany(companyId).stream().findFirst().map(i -> get(i.getId()));
    }

    /**
     * The company question that would name who reported a position, when nobody is named yet.
     *
     * <p>The other half of the "Reported by" line: a firm on file opens its record, and one not
     * on file yet but already asked about opens the question, because answering it is how the
     * reading gains its reporter ({@link IntakeHousekeeping#attributeUnreported}).
     */
    @Transactional(readOnly = true)
    public java.util.Optional<IntakeItemResponse> pendingCompanyForPosition(Long positionId) {
        requireEnabled();
        return itemSources.pendingCompanyItemsForPosition(positionId).stream().findFirst().map(this::get);
    }

    /**
     * The {@code NEW_VESSEL} shortlist, joined to the fleet as it stands.
     *
     * <p><b>The particulars are fetched rather than stored, and that is the whole reason this
     * method exists.</b> The payload holds what the search compared and why, which is a record
     * of an event and must not move. The hull's own figures are not: an item can sit in this
     * queue for weeks while somebody fills in her deadweight or attaches her owner, and a
     * shortlist quoting the fleet as it was when the email landed would disagree with the
     * vessel screen the reviewer has open in the other tab. Fetching also means the forty-odd
     * items already waiting gain the detail without a migration or a re-parse.
     *
     * <p>Two queries for the whole shortlist, never one per row: the owner comes down the
     * entity graph and the former names in one {@code in} clause. Those names are here because
     * this queue's most valuable answer is "she is on file under the name she carried three
     * owners ago", and a shortlist that does not print them hides the evidence for the very
     * case it was built to catch.
     */
    private List<IntakeSuggestionResponse> suggestionsFor(JsonNode payload) {
        if (payload == null) return null;
        JsonNode listed = payload.path("suggestions");
        if (!listed.isArray() || listed.isEmpty()) return null;

        List<Long> ids = new ArrayList<>();
        listed.forEach(s -> {
            long vesselId = s.path("vesselId").asLong();
            if (vesselId > 0) ids.add(vesselId);
        });
        Map<Long, Vessel> onFile = ids.isEmpty() ? Map.of()
                : vessels.findWithOwnerByIdIn(ids).stream()
                        .collect(Collectors.toMap(Vessel::getId, v -> v));
        Map<Long, List<VesselExNameResponse>> formerNames = ids.isEmpty() ? Map.of()
                : exNames.findByVesselIds(ids).stream()
                        .collect(Collectors.groupingBy(e -> e.getVessel().getId(),
                                LinkedHashMap::new,
                                Collectors.mapping(mapper::toVesselExNameResponse,
                                        Collectors.toList())));

        List<IntakeSuggestionResponse> out = new ArrayList<>(listed.size());
        listed.forEach(s -> {
            Long vesselId = s.path("vesselId").asLong() > 0 ? s.path("vesselId").asLong() : null;
            // Deleted since the item was raised: the row stays, without a record behind it.
            // Dropping it would leave the drawer showing fewer hulls than the queue counted.
            Vessel v = vesselId == null ? null : onFile.get(vesselId);
            out.add(new IntakeSuggestionResponse(
                    vesselId,
                    s.path("name").asText(null),
                    s.path("imoNumber").asText(null),
                    s.path("reason").asText(null),
                    v == null ? null : mapper.toVesselResponse(
                            v, formerNames.getOrDefault(v.getId(), List.of()))));
        });
        return List.copyOf(out);
    }

    /** What the source said about this item's hull, assembled for the drawer. */
    public VesselLookupResponse lookupFor(IntakeItem item) {
        if (!lookups.isEnabled()) return null;
        VesselLookup row = lookups.forItem(item.getId()).orElse(null);
        if (row == null) return null;

        // Scored against exactly the facts the lookup itself used - asking the service rather
        // than rebuilding them here. A second, thinner set would print weaker evidence than
        // the stored confidence was earned on, which is precisely the contradiction this once
        // shipped with: "name only, uncorroborated" beside 63%.
        Vessel vessel = item.getVesselId() == null ? null
                : vessels.findById(item.getVesselId()).orElse(null);
        VesselLookupService.Known known = lookups.knownFacts(item);
        LookupMatcher.Known facts = known != null ? known.facts()
                : new LookupMatcher.Known(item.getSubjectLabel(), null, null, null);
        // Assembled by the lookup service, which the vessel's own screen also calls - the two
        // must not drift into different ideas of what the confidence figure rests on.
        return lookups.describe(row, vessel, facts);
    }

    /** Which fields a {@code VESSEL_FIELDS} accept may name, for the UI to render and check. */
    public java.util.Map<String, String> vesselFields() {
        requireEnabled();
        return VesselFieldDiff.fields();
    }

    /**
     * The boards this queue reads.
     *
     * <p>Feed sources with one flag set, listed here so the Intake tab does not need a second
     * table of the same bookmarks. What the tab shows of them is deliberately narrow — the
     * name, whether it is on, when it last fetched and what came of it — because a source is
     * edited on the Feed tab, where the kinds it does not read live beside it.
     */
    @Transactional(readOnly = true)
    public List<com.chartering.dto.FeedSourceResponse> sources() {
        requireEnabled();
        Map<Long, Long> counts = feedItems.countBySource().stream()
                .collect(Collectors.toMap(r -> (Long) r[0], r -> (Long) r[1]));
        return sources.findReadIntoIntake().stream()
                .map(s -> mapper.toFeedSourceResponse(s, counts.getOrDefault(s.getId(), 0L), true))
                .toList();
    }

    // ------------------------------------------------------------------ the log

    /**
     * Which queue the waiting list is showing. The two doors have separate queues, each with its
     * own predicate, so the list asks for one at a time rather than a merged page: a merge would
     * need both tables sorted together in memory, and a page of mail and boards interleaved by
     * date reads as one stream the sweep does not actually take.
     */
    public enum WaitingSource { MAIL, WEB }

    /**
     * What the sweep has yet to read, one door at a time, in the order the sweep takes it.
     *
     * <p>The same {@code since} and {@code floor} the status counts from, taken from one settings
     * snapshot, so the list and the header number cannot disagree about what is inside the lookback.
     * Mail's window counts from arrival, capped at twice the lookback (see
     * {@code ParsedEmailRepository#unparsed}). Each row is a projection (see
     * {@code ParsedEmailRepository#waiting}) and no body crosses the wire.
     *
     * <p>Page size is clamped rather than rejected: a list asking for ten thousand rows gets a
     * hundred, the largest page a person can usefully read, and nothing breaks.
     */
    @Transactional(readOnly = true)
    public PageResponse<WaitingArrivalResponse> waiting(WaitingSource source, int page, int size) {
        requireEnabled();
        Pageable pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100));
        ParserSettings.Values values = settings.values();
        Page<WaitingArrivalResponse> found = source == WaitingSource.WEB
                ? feedItems.waitingForIntake(values.receivedSince(), pageable)
                : parsedEmails.waiting(values.receivedSince(), values.receivedFloor(), pageable);
        return PageResponse.from(found);
    }

    @Transactional(readOnly = true)
    public PageResponse<ParsedEmailResponse> parsed(ParseStatus status, Pageable pageable) {
        requireEnabled();
        Page<ParsedEmail> page = status == null
                ? parsedEmails.findByStatusNotOrderByParsedAtDesc(ParseStatus.QUEUED, pageable)
                : parsedEmails.findByStatusOrderByParsedAtDesc(status, pageable);
        // No rawJson in the list: it is the model's whole answer and a page of twenty would
        // be a megabyte of JSON to render a table of counts.
        return PageResponse.from(page.map(p -> mapper.toParsedEmailResponse(p, null)));
    }

    @Transactional(readOnly = true)
    public ParsedEmailResponse parsedDetail(Long id) {
        requireEnabled();
        ParsedEmail p = parsedEmails.findWithMessageById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Parsed email", id));
        return mapper.toParsedEmailResponse(p, p.getRawJson());
    }

    /**
     * Who has told us about one cargo.
     *
     * <p>Deliberately not behind the parser switch. A cargo's sources are part of the cargo
     * and are shown on its own drawer; a deployment that has turned the parser off still has
     * whatever rows were written while it was on, and hiding them would make a merged cargo
     * look like one somebody typed.
     *
     * <p>Arrivals from the desk's own addresses are left out. The sweep reads the Sent folder
     * as well as the inbox, so a reply of ours quoting a cargo is recorded as an arrival, and
     * listing the desk among the people who sent it the cargo answers nothing. Filtered here
     * rather than refused at intake, so the setting covers rows already stored and a changed
     * list applies at once.
     */
    @Transactional(readOnly = true)
    public List<CargoSourceResponse> cargoSources(Long cargoId) {
        Set<String> own = settingsService.ownAddresses();
        return cargoSources.findByCargoIdOrderByReportedAtDesc(cargoId).stream()
                .filter(s -> !SettingsService.isOwn(s.getFromAddress(), own))
                .map(mapper::toCargoSourceResponse)
                .toList();
    }

    /**
     * The probable duplicates waiting against one cargo, each whole, for its drawer to stack.
     *
     * <p>Asked of the cargo the question is stacked on, not of the arrival: the drawer shows what
     * the other brokers' readings say against this record, and an ACCEPT here merges into it. Each
     * item goes through {@link #get} so the stack carries the same reading, reasons and sources
     * the item's own screen does. Empty when nothing is waiting, and a cargo from another desk
     * finds nothing for the same reason every other lookup by id does.
     */
    @Transactional(readOnly = true)
    public List<IntakeItemResponse> possibleDuplicates(Long cargoId) {
        requireEnabled();
        return items.pendingCargoMerge(cargoId).stream().map(i -> get(i.getId())).toList();
    }

    // ------------------------------------------------------------------ internals

    IntakeItem load(Long id) {
        return items.findWithEmailById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Intake item", id));
    }

    /** The payload as a tree, or null when this version cannot read it. */
    private JsonNode payloadOf(IntakeItem item) {
        try {
            return json.readTree(item.getPayload());
        } catch (Exception e) {
            log.warn("Intake item {} has an unreadable payload: {}", item.getId(), e.getMessage());
            return null;
        }
    }

    private IntakeItemResponse toResponse(IntakeItem item, VesselLookupResponse lookup) {
        JsonNode payload;
        try {
            payload = json.readTree(item.getPayload());
        } catch (Exception e) {
            // One unreadable item must not take the page down with it. The row still lists,
            // with its label and its email, and the drawer says it cannot be applied.
            log.warn("Intake item {} has an unreadable payload: {}", item.getId(), e.getMessage());
            payload = null;
        }
        payload = refreshed(item, payload, false);
        return mapper.toIntakeItemResponse(item, payload, summarise(item, payload), lookup);
    }

    /**
     * A waiting {@code VESSEL_FIELDS} item with its rows worked out again against her record as
     * it stands — see {@link VesselFieldDiff#preview}. The stored rows are the comparison made
     * the day the email arrived, under that day's rules; a question still waiting should be
     * asked about today's record, in today's terms. Answered items keep their stored rows,
     * which are the record of what was decided.
     *
     * <p><b>{@code dropSettled} is the detail call only, and the split is the one the sources
     * and the lookup already make.</b> Leaving out what these senders have settled needs this
     * item's arrivals and the hull's decisions - two more queries per row, on a page of twenty
     * rows that print one line each. It matters on the drawer, which is where an accept is
     * answered against exactly the rows on screen; a decision is normally made by answering the
     * very item that raised it, so a list row that counts one extra is both rare and harmless.
     *
     * <p>Only the response changes: the payload in the table is left as it was.
     */
    private JsonNode refreshed(IntakeItem item, JsonNode payload, boolean dropSettled) {
        if (payload == null || item.getStatus() != IntakeItemStatus.PENDING
                || !(payload instanceof com.fasterxml.jackson.databind.node.ObjectNode obj)) {
            return payload;
        }
        if (item.getKind() == IntakeItemKind.COMPANY_DETAILS) return refreshedCompany(item, obj);
        if (item.getKind() != IntakeItemKind.VESSEL_FIELDS) return payload;
        try {
            IntakePayloads.VesselFields stored = json.treeToValue(payload, IntakePayloads.VesselFields.class);
            if (stored.vessel() == null || stored.vesselId() == null) return payload;
            Vessel vessel = vessels.findById(stored.vesselId()).orElse(null);
            if (vessel == null) return payload;
            // Asked of the service, which is also what an accept answers against: two copies of
            // "which rows is this item still asking about" would agree until one was edited.
            obj.set("diffs", json.valueToTree(dropSettled
                    ? itemStore.shown(item, vessel, stored)
                    : VesselFieldDiff.preview(vessel, stored.vessel()).conflicts()));
        } catch (Exception e) {
            log.warn("Intake item {}: could not recompare with the record: {}", item.getId(), e.getMessage());
        }
        return payload;
    }

    /**
     * A waiting company question, compared again against the firm as it stands.
     *
     * <p>The same argument the vessel rows make, and it bites harder here: these items are the
     * slowest in the queue to be answered and the likeliest to be answered <em>elsewhere</em> —
     * somebody adds the address on the People tab because they needed it that morning, and the
     * item is still asking a week later. Re-reading the comparison means what the drawer offers
     * is what is genuinely missing now, and an item with nothing left in it says so instead of
     * proposing writes that would change nothing.
     *
     * <p>Only the response changes; the stored payload is left as it was raised.
     */
    private JsonNode refreshedCompany(IntakeItem item,
                                      com.fasterxml.jackson.databind.node.ObjectNode payload) {
        if (item.getCompanyId() == null) return payload;
        try {
            IntakePayloads.CompanyDetails stored =
                    json.treeToValue(payload, IntakePayloads.CompanyDetails.class);
            if (stored.draft() == null) return payload;
            payload.set("comparison", json.valueToTree(paste.compare(
                    CompanyStyleIntake.requestFor(item.getCompanyId(), stored.draft()))));
        } catch (Exception e) {
            log.warn("Intake item {}: could not recompare with the company: {}",
                    item.getId(), e.getMessage());
        }
        return payload;
    }

    /**
     * The one line the list row prints under the name.
     *
     * <p>Built from the payload rather than stored, because it is a rendering of it and a
     * stored copy is a second version to keep in step. Built on the server rather than in the
     * browser because the phone card and the table must not word it differently.
     */
    private static String summarise(IntakeItem item, JsonNode payload) {
        if (payload == null) return "This item cannot be read by this version.";
        return switch (item.getKind()) {
            case NEW_VESSEL -> {
                int suggestions = payload.path("suggestions").size();
                yield suggestions == 0
                        ? "Not on file. No similar vessels found."
                        : "Not on file. " + suggestions + " similar vessel(s) to check.";
            }
            case VESSEL_FIELDS -> {
                int diffs = payload.path("diffs").size();
                int filled = payload.path("filled").size();
                String head = diffs + (diffs == 1 ? " field differs" : " fields differ");
                if (filled > 0) head += "; " + filled + " empty field(s) already filled";
                // How she was identified belongs on the row, not only in the drawer: a
                // former-name match is the one worth opening first, and a queue that reads
                // the same for all three gives no reason to open any particular one.
                String matched = matchLabel(payload.path("matchedBy").asText(null));
                yield matched == null ? head : matched + " · " + head;
            }
            case CARGO_MERGE -> {
                JsonNode reasons = payload.path("reasons");
                List<String> parts = new ArrayList<>();
                reasons.forEach(r -> parts.add(r.asText()));
                yield parts.isEmpty() ? "Looks like a cargo already in hand."
                        : String.join("; ", parts);
            }
            case COMPANY_DETAILS -> {
                JsonNode changes = payload.path("changes");
                List<String> parts = new ArrayList<>();
                changes.forEach(c -> parts.add(c.asText()));
                // The firm this is about, named on the row: the queue is read as a list of
                // things, and "3 fields differ" about nobody in particular is not one.
                String firm = payload.path("companyName").asText(null);
                String head = parts.isEmpty() ? "Signed a circular." : String.join("; ", parts);
                yield firm == null ? head : "Against " + firm + " — " + head;
            }
        };
    }

    /**
     * The match code as a phrase, or null when there is nothing to say.
     *
     * <p>Anything unrecognised comes back as it stands rather than as null: items raised
     * before the payload carried a code hold an English sentence, and printing it is better
     * than dropping the one fact the row most needs.
     */
    private static String matchLabel(String code) {
        if (code == null || code.isBlank()) return null;
        return switch (code) {
            case "IMO" -> "Matched by IMO";
            case "NAME" -> "Matched by name";
            case "EX_NAME" -> "Matched by a former name";
            default -> code;
        };
    }

    private void requireEnabled() {
        availability.require();
    }
}
