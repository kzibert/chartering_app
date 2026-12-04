package com.chartering.controller;

import com.chartering.dto.ApplyLookupRequest;
import com.chartering.dto.CargoSourceResponse;
import com.chartering.dto.CloudModelsResponse;
import com.chartering.dto.LinkSenderRequest;
import com.chartering.dto.IgnoreRequest;
import com.chartering.dto.FeedSourceResponse;
import com.chartering.dto.IntakeItemResponse;
import com.chartering.dto.IntakePasteCompanyComparison;
import com.chartering.dto.IntakePasteCompanyRequest;
import com.chartering.dto.IntakePasteCompanyResponse;
import com.chartering.dto.IntakePasteDraftResponse;
import com.chartering.dto.IntakePasteRequest;
import com.chartering.dto.IntakeResolveRequest;
import com.chartering.dto.IntakeStatusResponse;
import com.chartering.dto.LeaveOutRequest;
import com.chartering.dto.LeaveOutResponse;
import com.chartering.dto.PageResponse;
import com.chartering.dto.ParseMessagesRequest;
import com.chartering.dto.ParsedEmailResponse;
import com.chartering.dto.ParserSettingsRequest;
import com.chartering.dto.ParserSettingsResponse;
import com.chartering.dto.QueueMessagesRequest;
import com.chartering.dto.QueueMessagesResponse;
import com.chartering.dto.SweepResponse;
import com.chartering.dto.WaitingArrivalResponse;
import com.chartering.model.IntakeItemKind;
import com.chartering.model.IntakeItemStatus;
import com.chartering.model.ParseStatus;
import com.chartering.service.ParserSettings;
import com.chartering.service.parser.EmailParseRunner;
import com.chartering.service.parser.EmailParserClient;
import com.chartering.service.parser.IntakePasteService;
import com.chartering.service.parser.ParserAvailability;
import com.chartering.service.parser.IntakeQueryService;
import com.chartering.service.parser.IntakeHousekeeping;
import com.chartering.service.parser.IntakeReview;
import com.chartering.service.parser.ParserSweepService;
import com.chartering.service.lookup.VesselLookupService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Intake: incoming mail read by the local model into cargoes and open positions.
 *
 * <p><b>A local-only feature, like the Analysis workbench.</b> The model is an HTTP endpoint
 * on a machine with a GPU — the sibling {@code chartering-ml} project — and the hosted
 * deployment can reach no such thing, so {@code PARSER_ENABLED} is false there and
 * everything here except {@code /status} answers 404. The status endpoint always answers,
 * because the UI asks it to decide whether the tab exists at all.
 *
 * <p><b>What lands without anybody looking, and what waits.</b> A position for a hull already
 * on file and a cargo nothing else looks like are written straight through — both only add,
 * and a wrong one is superseded or deleted. A particular that disagrees with the record, a
 * hull nobody has heard of, and a cargo that looks like one already in hand stop and become
 * items on this queue, because those are the readings that would overwrite something a
 * person put there.
 */
@RestController
@RequestMapping("/api/v1/intake")
@RequiredArgsConstructor
@Tag(name = "Intake",
        description = "Incoming mail read into cargoes and positions by the local model "
                + "(local deployments only)")
public class IntakeController {

    private final IntakeQueryService queries;
    private final IntakeReview review;
    private final IntakeHousekeeping housekeeping;
    private final ParserSweepService sweeps;
    private final EmailParseRunner runner;
    private final ParserAvailability availability;
    private final ParserSettings settings;
    private final VesselLookupService lookupService;
    private final IntakePasteService paste;
    private final EmailParserClient parserClient;
    private final com.chartering.service.feed.FeedFetchService fetches;

    // ------------------------------------------------------------------ pasted text

    @PostMapping("/paste")
    @Operation(summary = "Read pasted text into drafts, writing nothing",
            description = "A cargo offer, a position, a vessel's description or a company's full "
                    + "style — or several in one. Cargoes, vessels and positions are read by the "
                    + "model and returned as the request bodies the ordinary forms send, with the "
                    + "hull, ports and areas already resolved and any live cargo it duplicates "
                    + "named. The company block is read without the model and comes back with "
                    + "every company on file it might be, and why. Nothing is stored: each part "
                    + "is accepted through its own form. With the model down, only the company "
                    + "block is returned and modelError says so.")
    public ResponseEntity<IntakePasteDraftResponse> readPaste(@Valid @RequestBody IntakePasteRequest req) {
        return ResponseEntity.ok(paste.read(req));
    }

    @PostMapping("/paste/company/compare")
    @Operation(summary = "Set a pasted company against the one on file it was matched to",
            description = "Send companyId with the parsed company, people and contacts. Returns "
                    + "the fields where the text differs from the record, which person on file "
                    + "each parsed person appears to be, and which parsed contacts the company "
                    + "already has — people and contacts index-aligned with the request. Writes "
                    + "nothing.")
    public ResponseEntity<IntakePasteCompanyComparison> comparePastedCompany(
            @RequestBody IntakePasteCompanyRequest req) {
        return ResponseEntity.ok(paste.compare(req));
    }

    @PostMapping("/paste/company")
    @Operation(summary = "Accept a pasted company: create it, or add its people and contacts to one on file",
            description = "One transaction and one change set. A company on file is only added "
                    + "to — never renamed or re-described — and people already on it are reused "
                    + "by name, addresses and numbers already on it skipped and listed. Nothing "
                    + "is flagged main or for circulation.")
    public ResponseEntity<IntakePasteCompanyResponse> acceptPastedCompany(
            @Valid @RequestBody IntakePasteCompanyRequest req) {
        return ResponseEntity.ok(paste.acceptCompany(req));
    }

    // ------------------------------------------------------------------ status

    @GetMapping("/status")
    @Operation(summary = "Whether this deployment reads its mail with a model, and how that is going",
            description = "The one endpoint here that answers when the feature is off — it "
                    + "returns enabled=false and nothing else, which is what tells the UI to "
                    + "leave the tab out of the navigation rather than show one that errors "
                    + "when clicked. It also reaches the model server, so it is the slowest "
                    + "status call in the app; the connect timeout is short for that reason.")
    public ResponseEntity<IntakeStatusResponse> status() {
        return ResponseEntity.ok(queries.status());
    }

    // ------------------------------------------------------------------ sweeping

    @PostMapping("/sweep")
    @Operation(summary = "Read the mail now, one batch or everything",
            description = "Returns immediately: a sweep is minutes of somebody else's GPU, so "
                    + "holding an HTTP request open for it would be its own bug report. Poll "
                    + "GET /sweep and watch `running`. Works whatever the interval is set to, "
                    + "including 0 — off means the timer does not run it, not that it cannot "
                    + "be run. With all=true the run keeps going batch after batch until the "
                    + "unread mail is used up, the model server stops answering, or a stop is "
                    + "asked for; it is refused with 409 while another run is going, because "
                    + "a second run queued behind it would only find what the first left.")
    public ResponseEntity<SweepResponse> sweep(
            @Parameter(description = "true for Parse everything; false (the default) for one batch")
            @RequestParam(name = "all", defaultValue = "false") boolean all) {
        sweeps.requestSweep(all);
        return ResponseEntity.accepted().body(currentSweep());
    }

    @PostMapping("/parse")
    @Operation(summary = "Read the messages picked on the Mailbox tab",
            description = "Reads exactly the messages named, whatever their age: a person chose "
                    + "them, so the lookback does not apply. Messages already read are counted "
                    + "as skipped rather than read again, and an id not on this desk is treated "
                    + "the same way. Returns immediately, like the sweep; poll GET /sweep. "
                    + "Refused with 409 while another run is going.")
    public ResponseEntity<SweepResponse> parse(@Valid @RequestBody ParseMessagesRequest req) {
        sweeps.requestParse(req.getMailMessageIds());
        return ResponseEntity.accepted().body(currentSweep());
    }

    @PostMapping("/queue")
    @Operation(summary = "Add the messages picked on the Mailbox tab to the waiting list",
            description = "Reads nothing now. Each picked message is recorded as queued, and the sweep "
                    + "takes it on its next pass whatever its age, ahead of the ordinary arrivals. "
                    + "Read into Intake (POST /parse) is the one that reads at once. Messages already "
                    + "read are skipped unless reread is true, in which case they are queued again and "
                    + "their new reading replaces the old one on the same parse row. Messages with no "
                    + "text body and ids not on this desk are skipped; a message already queued is counted "
                    + "as queued and left as it is. The response also lists each picked message in the order "
                    + "sent, with its outcome: QUEUED, REQUEUED (a failed or ignored row queued again), "
                    + "ALREADY_QUEUED, REREAD (a read row queued again), ALREADY_READ (with the row's "
                    + "parseStatus and parsedAt), NO_TEXT or NOT_FOUND. Subject and sender come with every "
                    + "message found.")
    public ResponseEntity<QueueMessagesResponse> queue(@Valid @RequestBody QueueMessagesRequest req) {
        // Gated like the other intake actions: the same 404 where the feature is not part of this deployment.
        availability.require();
        EmailParseRunner.QueueOutcome outcome = runner.queue(req.getMailMessageIds(), req.isReread());
        return ResponseEntity.ok(new QueueMessagesResponse(outcome.queued(), outcome.skipped(),
                outcome.items().stream().map(IntakeController::queuedMessage).toList()));
    }

    /** The runner's per-id answer as the screen reads it. Parse status and time are for a row already read only. */
    private static QueueMessagesResponse.Message queuedMessage(EmailParseRunner.QueueOutcome.Item item) {
        boolean alreadyRead = item.result() == EmailParseRunner.QueueOutcome.Result.ALREADY_READ;
        return new QueueMessagesResponse.Message(item.mailMessageId(), item.subject(), item.fromAddress(),
                item.result().name(),
                alreadyRead ? item.parseStatus().name() : null,
                alreadyRead ? item.parsedAt() : null);
    }

    @PostMapping("/sweep/stop")
    @Operation(summary = "Stop the run going on this desk",
            description = "Asks the run to stop before its next message. The message being read "
                    + "is not abandoned: a model call in flight finishes and is recorded, which "
                    + "is minutes of work that cannot be cut off cleanly. A no-op when this desk "
                    + "has no run going, and cannot stop another desk's run.")
    public ResponseEntity<Void> stopSweep() {
        sweeps.requestStop();
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/sweep")
    @Operation(summary = "Whether a sweep is running, and what the last one did")
    public ResponseEntity<SweepResponse> sweepStatus() {
        return ResponseEntity.ok(currentSweep());
    }

    /**
     * The sweep as this caller's desk may see it.
     *
     * <p>{@code running} is installation-wide, as it always was: the buttons have to be disabled
     * while any run is going, since only one can. What the run is doing (its mode, progress and
     * stop state) is answered for the caller's own desk only, and the last report is the desk's
     * own, so another desk's run shows as running with nothing about it.
     */
    private SweepResponse currentSweep() {
        ParserSweepService.Progress p = sweeps.progress();
        ParserSweepService.SweepReport r = sweeps.lastReport();
        String mode = p != null ? p.mode() : r != null ? r.mode() : null;
        Integer progress = p != null ? p.handled() : null;
        Integer total = p != null ? p.total() : null;
        Boolean stopRequested = p != null ? p.stopRequested() : null;
        if (r == null) {
            return new SweepResponse(sweeps.isRunning(), null, null, null, null, null, null,
                    null, null, null, mode, progress, total, stopRequested, null);
        }
        return new SweepResponse(sweeps.isRunning(), r.read(), r.failed(), r.skipped(),
                r.positions(), r.cargoes(), r.items(), r.unreachable(), r.message(),
                r.finishedAt(), mode, progress, total, stopRequested, r.stopped());
    }

    // ------------------------------------------------------------------ the queue

    @GetMapping("/items")
    @Operation(summary = "The review queue",
            description = "Oldest first by default, which is what a queue means. Filter by "
                    + "kind to work through one sort of question at a time — the three ask "
                    + "quite different things and answering thirty of one is faster than "
                    + "answering ten of each.")
    public ResponseEntity<PageResponse<IntakeItemResponse>> items(
            @Parameter(description = "NEW_VESSEL, VESSEL_FIELDS or CARGO_MERGE")
            @RequestParam(required = false) IntakeItemKind kind,
            @Parameter(description = "Defaults to PENDING — the queue. Pass ACCEPTED or "
                    + "REJECTED to read back what was decided.")
            @RequestParam(required = false, defaultValue = "PENDING") IntakeItemStatus status,
            @Parameter(description = "false is the queue, true the questions kept for the "
                    + "record on the Minor updates sub-tab; left out, both")
            @RequestParam(required = false) Boolean minor,
            @PageableDefault(size = 25, sort = "createdAt", direction = Sort.Direction.ASC)
            Pageable pageable) {
        return ResponseEntity.ok(queries.search(kind, status, minor, pageable));
    }

    @GetMapping("/companies/{companyId}/pending")
    @Operation(summary = "The company question waiting about one firm, if any",
            description = "What the company's own record asks before offering \"Update from "
                    + "correspondence\": the details every email from the firm has carried, "
                    + "aggregated into one item, minor or not. 204 when nothing is waiting.")
    public ResponseEntity<IntakeItemResponse> pendingForCompany(@PathVariable Long companyId) {
        return queries.pendingForCompany(companyId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @GetMapping("/positions/{positionId}/company-pending")
    @Operation(summary = "The company question that would name who reported a position",
            description = "Asked where a position has no reporter: the signature it was read "
                    + "from named a firm that is not on file yet, and the question to add it is "
                    + "waiting. Answering it names the reporter on the position. 204 when the "
                    + "position has a reporter or nothing is waiting.")
    public ResponseEntity<IntakeItemResponse> pendingCompanyForPosition(@PathVariable Long positionId) {
        return queries.pendingCompanyForPosition(positionId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @GetMapping("/items/{id}")
    @Operation(summary = "One item, with the whole reading behind it")
    public ResponseEntity<IntakeItemResponse> item(@PathVariable Long id) {
        return ResponseEntity.ok(queries.get(id));
    }

    @PostMapping("/items/{id}/resolve")
    @Operation(summary = "Answer one item",
            description = "ACCEPT does the proposed thing: create the vessel, write the "
                    + "ticked fields, merge the cargo. ALTERNATIVE does the other one — link "
                    + "the position to a vessel already on file, keep the cargo as a row "
                    + "of its own, or - on a VESSEL_FIELDS item - say that the matched hull "
                    + "is not this ship at all, which creates the vessel the email describes "
                    + "and withdraws the reading this email put on the other one — and it writes too, which is why it is not called a "
                    + "rejection. DISCARD writes nothing.\n\n"
                    + "On a VESSEL_FIELDS item, `fields` names which differences to accept; "
                    + "leaving it out accepts all of them, and `corrections` carries a value "
                    + "typed by hand for any of them, which is written instead of the email's.\n\n"
                    + "What is *not* accepted is remembered: a row left unticked, and a row "
                    + "corrected, record that value as declined from the firms that sent it, so "
                    + "tomorrow's copy of the same list does not ask again.")
    public ResponseEntity<IntakeItemResponse> resolve(@PathVariable Long id,
                                                      @Valid @RequestBody IntakeResolveRequest req) {
        // Before the write: the read that ends this method is gated too, but by then the
        // write had committed and the caller was told 404 for something that happened.
        availability.require();
        review.resolve(id, req.getAction(), req.getFields(), req.getCorrections(),
                req.getVesselId(), req.getNote(), currentUser());
        // Re-read rather than mapping what the write returned: accepting can change the row
        // it is about, and the screen should show what is now on file rather than what the
        // service was holding half way through.
        return ResponseEntity.ok(queries.get(id));
    }

    @PostMapping("/items/{id}/company")
    @Operation(summary = "Answer a company question with what was ticked",
            description = "The accept half of a COMPANY_DETAILS item. It takes the same body "
                    + "the paste review sends and goes through the same service, so a "
                    + "signature read off a board and the same signature pasted into the "
                    + "modal are allowed to write exactly the same things: a company on file "
                    + "changes only in the fields named in companyChanges, a person only "
                    + "where existingPersonId says which, a contact only where "
                    + "existingContactId does. Everything else adds, and nothing arrives "
                    + "flagged main or for circulation.\n\n"
                    + "Refusing one goes through /resolve with DISCARD, which also stops the "
                    + "same signature being raised again.")
    public ResponseEntity<IntakePasteCompanyResponse> acceptCompany(
            @PathVariable Long id,
            @Valid @RequestBody IntakePasteCompanyRequest req) {
        // Before the write: the read that ends this method is gated too, but by then the
        // write had committed and the caller was told 404 for something that happened.
        availability.require();
        var applied = review.acceptCompanyDetails(id, req, currentUser());
        // Its own transaction, after the firm and its addresses are committed: what this
        // signature already put on Open Fleet and Cargoes gains its reporter now rather than
        // at the next timed pass. See IntakeHousekeeping.attributeUnreported.
        housekeeping.attributeUnreported();
        return ResponseEntity.ok(applied);
    }

    // ------------------------------------------------------------------ web sources

    @GetMapping("/sources")
    @Operation(summary = "The open boards read into this queue",
            description = "ship.gr's Open Cargoes and Open Ships pages are circulars the same "
                    + "firms paste by hand, so they are read by the same model as the "
                    + "mailbox. They are ordinary feed sources with one flag set: the Feed "
                    + "tab fetches them once and both features read the same stored copy, "
                    + "rather than two fetchers asking somebody else's server for the same "
                    + "bytes.")
    public ResponseEntity<java.util.List<FeedSourceResponse>> sources() {
        return ResponseEntity.ok(queries.sources());
    }

    @PostMapping("/sources/fetch")
    @Operation(summary = "Fetch the boards now",
            description = "Reads the pages and stores what is new. It does not parse: the "
                    + "sweep does that, and the two are apart for the reason the mail sync "
                    + "and the sweep are — one is seconds of somebody else's web server, the "
                    + "other is minutes of a GPU. Returns at once; the tab watches the "
                    + "source list for what arrived.")
    public ResponseEntity<Void> fetchSources(
            @RequestParam(required = false) Long sourceId) {
        fetches.requestIntakeFetch(sourceId);
        return ResponseEntity.accepted().build();
    }

    // ------------------------------------------------------------- the outside source

    @PostMapping("/items/{id}/lookup")
    @Operation(summary = "Look this hull up on the configured outside source, now",
            description = "Runs one search and replaces whatever was found before. Lookups "
                    + "also run unattended for items as they land in the queue; this is the "
                    + "button for the one you are looking at.\n\n"
                    + "Everything it returns is a proposal — nothing is written to a vessel "
                    + "until POST /items/{id}/apply-lookup names the fields to believe.")
    public ResponseEntity<IntakeItemResponse> lookup(@PathVariable Long id) {
        // Before the write: the read that ends this method is gated too, but by then the
        // write had committed and the caller was told 404 for something that happened.
        availability.require();
        lookupService.lookUpNow(id);
        // If the number that came back is already on a hull here, this item was never a
        // question about creating a ship — it is a question about her particulars, and the
        // reader should get that answer with the search rather than on the next pass. An IMO
        // is identity; see IntakeHousekeeping#reconcileIdentifiedHulls.
        housekeeping.reconcileIdentifiedHulls();
        return ResponseEntity.ok(queries.get(id));
    }

    @PostMapping("/items/{id}/apply-lookup")
    @Operation(summary = "Write the ticked figures from the lookup onto the vessel",
            description = "A separate action from accepting the email's figures, and "
                    + "deliberately: each write is one change set naming its origin, so the "
                    + "vessel's History tab can say which values came off the web, from which "
                    + "source, on which day. Folded into the email accept it would save a "
                    + "click and lose exactly that.\n\n"
                    + "`vesselId` is needed only on a NEW_VESSEL item, where no record exists "
                    + "until the item has been accepted.")
    public ResponseEntity<IntakeItemResponse> applyLookup(
            @PathVariable Long id, @Valid @RequestBody ApplyLookupRequest req) {
        // Before the write: the read that ends this method is gated too, but by then the
        // write had committed and the caller was told 404 for something that happened.
        availability.require();
        review.applyLookup(id, req.getFields(), req.getVesselId());
        return ResponseEntity.ok(queries.get(id));
    }

    // ------------------------------------------------------------- the sender's company

    @PostMapping("/items/{id}/link-sender")
    @Operation(summary = "Attach the company that sent the email to this vessel",
            description = "A position list from a broker who is not the owner on file is the "
                    + "ordinary case, and that the broker works this hull is worth keeping — "
                    + "it is who to ring about her. The capacity is chosen rather than "
                    + "assumed: owner displaces the owner on the record, the two broker roles "
                    + "sit alongside it. Uses the same rule as the vessel's own screen, so a "
                    + "company appears once per hull.\n\n"
                    + "`companyId` picks which sender, for an item several emails raised - two "
                    + "brokers on one hull is the ordinary case and both are worth keeping. It "
                    + "must be one of the item's own senders; anything else belongs on her "
                    + "record.")
    public ResponseEntity<IntakeItemResponse> linkSender(
            @PathVariable Long id, @Valid @RequestBody LinkSenderRequest req) {
        // Before the write: the read that ends this method is gated too, but by then the
        // write had committed and the caller was told 404 for something that happened.
        availability.require();
        review.linkSenderCompany(id, req.getRole(), req.getCompanyId(), req.getNotes());
        return ResponseEntity.ok(queries.get(id));
    }

    @GetMapping("/lookup-fields")
    @Operation(summary = "The particulars an outside source may supply, and what to call them",
            description = "Deliberately short: an IMO, a deadweight, a build year, a flag and "
                    + "a type. Draft, capacities, gear and fittings are absent because the "
                    + "sources do not carry them in a form worth trusting — a tracking page's "
                    + "draught is the AIS-reported loaded figure, not a design maximum.")
    public ResponseEntity<Map<String, String>> lookupFields() {
        return ResponseEntity.ok(com.chartering.service.lookup.LookupFields.fields());
    }

    @GetMapping("/vessel-fields")
    @Operation(summary = "The vessel particulars an accept may name, and what to call them",
            description = "So the review table labels a field the same way the vessel's own "
                    + "edit form does, without the two lists being kept in step by hand.")
    public ResponseEntity<Map<String, String>> vesselFields() {
        return ResponseEntity.ok(queries.vesselFields());
    }

    // ------------------------------------------------------------------ the log

    @GetMapping("/parsed")
    @Operation(summary = "What the parser has read",
            description = "The question a review queue cannot answer: not what needs you, but "
                    + "whether this morning's mail was read at all and what was made of it. "
                    + "Filter by FAILED to find what the model could not manage.")
    public ResponseEntity<PageResponse<ParsedEmailResponse>> parsed(
            @Parameter(description = "PARSED, FAILED, SKIPPED or IGNORED")
            @RequestParam(required = false) ParseStatus status,
            @PageableDefault(size = 25) Pageable pageable) {
        return ResponseEntity.ok(queries.parsed(status, pageable));
    }

    @GetMapping("/parsed/{id}")
    @Operation(summary = "One parse, including the model's answer verbatim",
            description = "The raw answer is here and not in the list: it is what settles "
                    + "whether the model read the email wrong or we filed its answer wrong, "
                    + "and it is far too large to put on every row of a page.")
    public ResponseEntity<ParsedEmailResponse> parsedDetail(@PathVariable Long id) {
        return ResponseEntity.ok(queries.parsedDetail(id));
    }

    @PostMapping("/parsed/{id}/reopen")
    @Operation(summary = "Queue an arrival to be read again",
            description = "Resets the attempt count on a failed row. A message that hit the "
                    + "retry ceiling while the workstation was switched off is not a message "
                    + "the model cannot read, and saying so should not mean editing the "
                    + "database by hand.\n\n"
                    + "Takes the id of the parse row rather than of the message, which is "
                    + "what lets it serve a board post as well — the Log lists these rows, so "
                    + "whatever is on screen has one.")
    public ResponseEntity<Void> reopen(@PathVariable Long id) {
        // Before the write: the read that ends this method is gated too, but by then the
        // write had committed and the caller was told 404 for something that happened.
        availability.require();
        runner.reopen(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/parsed/{id}/ignore")
    @Operation(summary = "Take a message out of the parser's hands for good",
            description = "The answer to a failure a person has looked at and does not want "
                    + "retried: the email that defeats the model every time, the forwarded "
                    + "thread with no position in it, the newsletter. Recorded rather than "
                    + "deleted - a row is what stops tomorrow's sweep finding the message "
                    + "again and spending another model call on it. Reversible: reopen puts "
                    + "it back in the queue.")
    public ResponseEntity<Void> ignoreParsed(@PathVariable Long id,
                                             @org.springframework.web.bind.annotation.RequestBody(required = false)
                                             @Valid IgnoreRequest req) {
        // Before the write: the read that ends this method is gated too, but by then the
        // write had committed and the caller was told 404 for something that happened.
        availability.require();
        runner.ignore(id, req == null ? null : req.getNote());
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ waiting

    @GetMapping("/waiting")
    @Operation(summary = "Arrivals the sweep has yet to read, in the order it takes them",
            description = "The list behind the Waiting to be read count. source=MAIL (the default) "
                    + "lists synced mail; source=WEB lists board posts read into Intake. Each row "
                    + "is what the queue prints and carries no body, so a page is cheap to fetch.\n\n"
                    + "Answers 404 where Intake is not available to the caller, like every other "
                    + "Intake query.")
    public ResponseEntity<PageResponse<WaitingArrivalResponse>> waiting(
            @Parameter(description = "MAIL (default) or WEB")
            @RequestParam(defaultValue = "MAIL") IntakeQueryService.WaitingSource source,
            @Parameter(description = "Zero-based page number")
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Rows per page, 1 to 100")
            @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(queries.waiting(source, page, size));
    }

    @PostMapping("/waiting/leave-out")
    @Operation(summary = "Take arrivals off the waiting list before the sweep reads them",
            description = "The judgement the Log's Ignore makes, made before the model is asked: "
                    + "a newsletter or a forwarded thread a person can already see is not worth a "
                    + "model call. Each one is recorded as IGNORED, so the sweep does not find it "
                    + "again, and Reopen on the Log puts it back.\n\n"
                    + "Returns how many were taken off. An arrival already read or already left "
                    + "out is not counted and is not changed.")
    public ResponseEntity<LeaveOutResponse> leaveOut(@Valid @RequestBody LeaveOutRequest req) {
        // Gated here rather than in the runner: the runner is also the sweep's own worker and is
        // not a place where a request's availability is decided. Same 404 as every other gate.
        availability.require();
        int leftOut = runner.leaveOut(req.getMailMessageIds(), req.getFeedItemIds(), req.getNote());
        return ResponseEntity.ok(new LeaveOutResponse(leftOut));
    }

    // ------------------------------------------------------------------ cargo sources

    @GetMapping("/cargoes/{cargoId}/sources")
    @Operation(summary = "Everyone who has told us about this cargo",
            description = "What a merge is for: three brokers working one charterer's enquiry "
                    + "become one cargo, and this is what keeps 'who else is working this' "
                    + "answerable afterwards. Not behind the parser switch — a merged cargo's "
                    + "sources are part of the cargo, and hiding them on a deployment with "
                    + "the parser off would make it look like one somebody typed.")
    public ResponseEntity<java.util.List<CargoSourceResponse>> cargoSources(
            @PathVariable Long cargoId) {
        return ResponseEntity.ok(queries.cargoSources(cargoId));
    }

    @GetMapping("/cargoes/{cargoId}/possible-duplicates")
    @Operation(summary = "The probable duplicates waiting against this cargo",
            description = "Other enquiries that look like this cargo but were not certain enough to "
                    + "merge on arrival, stacked here for the drawer to show. Each is a waiting "
                    + "CARGO_MERGE item in the same shape as GET /items/{id}, so its reading, the "
                    + "reasons it was raised and its sources can be shown beside this cargo. "
                    + "Answering one with ACCEPT merges it into this cargo. An empty list when "
                    + "nothing is waiting. Behind the parser switch like the other item endpoints.")
    public ResponseEntity<java.util.List<IntakeItemResponse>> possibleDuplicates(
            @PathVariable Long cargoId) {
        return ResponseEntity.ok(queries.possibleDuplicates(cargoId));
    }

    // ------------------------------------------------------------------ settings

    @GetMapping("/settings")
    @Operation(summary = "How often the mailbox is read, and how much of it at a time",
            description = "Behind the parser switch like every other Intake endpoint: 404 where the "
                    + "caller has no model to read with here.")
    public ResponseEntity<ParserSettingsResponse> settings() {
        availability.require();
        return ResponseEntity.ok(toResponse(settings.values()));
    }

    @PutMapping("/settings")
    @Operation(summary = "Change the sweep interval, batch size, model address, few-shot examples or the cloud model",
            description = "An interval of 0 turns the timer off; Parse now still works. A "
                    + "lookback of 0 removes the age limit, so a sweep will reach back through "
                    + "the whole mailbox. A blank model address or name restores PARSER_URL / "
                    + "PARSER_MODEL. The few-shot examples (0 to 8, 0 is off) and their character "
                    + "budget are installation-wide and need a platform administrator. The cloud "
                    + "model's address and name are installation-wide too; its API key is never "
                    + "sent here - each person's browser holds their own and sends it with their "
                    + "Intake requests. Every field is optional, so the form can send one without holding the others.")
    public ResponseEntity<ParserSettingsResponse> updateSettings(
            @Valid @RequestBody ParserSettingsRequest req) {
        availability.require();
        // The address is its own write because it is its own question, and because a form that
        // did not send it must not be read as asking for the configured one back.
        if (req.getModelUrl() != null || req.getModelName() != null) {
            settings.updateEndpoint(req.getModelUrl(), req.getModelName());
        }
        if (req.getFewShotExamples() != null || req.getFewShotMaxChars() != null) {
            settings.updateFewShot(req.getFewShotExamples(), req.getFewShotMaxChars());
        }
        if (req.getCloudUrl() != null || req.getCloudModel() != null) {
            settings.updateCloud(req.getCloudUrl(), req.getCloudModel());
        }
        return ResponseEntity.ok(toResponse(
                settings.update(req.getSweepIntervalMinutes(), req.getSweepBatchSize(),
                        req.getSweepMaxAgeDays())));
    }

    @GetMapping("/settings/cloud-models")
    @Operation(summary = "The chat models the cloud provider serves to the caller's key",
            description = "Asks the cloud address in force for its /v1/models with the key this "
                    + "request carries (X-Parser-Key), and lists the chat models in it - speech, "
                    + "text-to-speech, moderation and inactive models left out. For the Settings "
                    + "card to offer as choices for the cloud model name. Always 200 once Intake "
                    + "exists: with no key, a refused key or a provider that does not answer, the "
                    + "list is empty and error says why, because the name can still be typed.")
    public ResponseEntity<CloudModelsResponse> cloudModels() {
        availability.require();
        try {
            return ResponseEntity.ok(new CloudModelsResponse(
                    parserClient.cloudModels().stream()
                            .map(m -> new CloudModelsResponse.Model(m.id(), m.ownedBy(), m.contextWindow()))
                            .toList(),
                    null));
        } catch (EmailParserClient.ParserUnavailableException e) {
            return ResponseEntity.ok(new CloudModelsResponse(java.util.List.of(), e.getMessage()));
        }
    }

    @DeleteMapping("/settings")
    @Operation(summary = "Back to the configured defaults",
            description = "The pacing, the model addresses and names (local and cloud) and the few-shot "
                    + "experiment together — they are one card, and a Reset that left any of them behind "
                    + "would leave the screen saying it is using defaults while it is not.")
    @ResponseStatus(HttpStatus.OK)
    public ResponseEntity<ParserSettingsResponse> resetSettings() {
        availability.require();
        settings.resetEndpoint();
        settings.resetFewShot();
        settings.resetCloud();
        return ResponseEntity.ok(toResponse(settings.reset()));
    }

    private ParserSettingsResponse toResponse(ParserSettings.Values v) {
        ParserSettings.Values defaults = ParserSettings.defaults();
        com.chartering.service.ModelEndpoint endpoint = settings.endpoint();
        ParserSettings.FewShot fewShot = settings.fewShot();
        ParserSettings.FewShot fewShotDefaults = ParserSettings.fewShotDefaults();
        com.chartering.service.ModelEndpoint cloud = settings.cloudEndpoint();
        return new ParserSettingsResponse(
                v.sweepIntervalMinutes(), v.sweepBatchSize(), v.sweepMaxAgeDays(),
                defaults.sweepIntervalMinutes(), defaults.sweepBatchSize(),
                defaults.sweepMaxAgeDays(),
                endpoint.url(), endpoint.model(),
                endpoint.urlCustomised(), endpoint.modelCustomised(),
                endpoint.configuredUrl(), endpoint.configuredModel(),
                fewShot.examples(), fewShot.maxChars(),
                fewShotDefaults.examples(), fewShotDefaults.maxChars(),
                cloud.url(), cloud.model(),
                cloud.urlCustomised(), cloud.modelCustomised(),
                cloud.configuredUrl(), cloud.configuredModel());
    }

    private static String currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null || !auth.isAuthenticated() ? null : auth.getName();
    }
}
