package com.chartering.controller;

import com.chartering.dto.ApplyLookupRequest;
import com.chartering.dto.CargoSourceResponse;
import com.chartering.dto.LinkSenderRequest;
import com.chartering.dto.IntakeItemResponse;
import com.chartering.dto.IntakePasteCompanyRequest;
import com.chartering.dto.IntakePasteCompanyResponse;
import com.chartering.dto.IntakeResolveRequest;
import com.chartering.dto.PageResponse;
import com.chartering.model.IntakeItemKind;
import com.chartering.model.IntakeItemStatus;
import com.chartering.service.parser.ParserAvailability;
import com.chartering.service.parser.IntakeQueryService;
import com.chartering.service.parser.IntakeHousekeeping;
import com.chartering.service.parser.IntakeReview;
import com.chartering.service.lookup.VesselLookupService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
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
public class IntakeReviewController {

    private final IntakeQueryService queries;
    private final IntakeReview review;
    private final IntakeHousekeeping housekeeping;
    private final ParserAvailability availability;
    private final VesselLookupService lookupService;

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

    private static String currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null || !auth.isAuthenticated() ? null : auth.getName();
    }
}
