package com.chartering.controller;

import com.chartering.dto.IgnoreRequest;
import com.chartering.dto.FeedSourceResponse;
import com.chartering.dto.IntakeStatusResponse;
import com.chartering.dto.LeaveOutRequest;
import com.chartering.dto.LeaveOutResponse;
import com.chartering.dto.PageResponse;
import com.chartering.dto.ParseMessagesRequest;
import com.chartering.dto.ParsedEmailResponse;
import com.chartering.dto.QueueMessagesRequest;
import com.chartering.dto.QueueMessagesResponse;
import com.chartering.dto.SweepResponse;
import com.chartering.dto.WaitingArrivalResponse;
import com.chartering.model.ParseStatus;
import com.chartering.service.parser.EmailParseRunner;
import com.chartering.service.parser.ParserAvailability;
import com.chartering.service.parser.IntakeQueryService;
import com.chartering.service.parser.ParserSweepService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Reading mail and board posts into Intake: the status, the sweep and its controls, the parse log,
 * the waiting list and the board sources. The feature overview is on IntakeReviewController.
 */
@RestController
@RequestMapping("/api/v1/intake")
@RequiredArgsConstructor
@Tag(name = "Intake",
        description = "Incoming mail read into cargoes and positions by the local model "
                + "(local deployments only)")
public class IntakeSweepController {

    private final IntakeQueryService queries;
    private final ParserSweepService sweeps;
    private final EmailParseRunner runner;
    private final ParserAvailability availability;
    private final com.chartering.service.feed.FeedFetchService fetches;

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
                outcome.items().stream().map(IntakeSweepController::queuedMessage).toList()));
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
}
