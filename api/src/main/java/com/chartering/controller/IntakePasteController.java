package com.chartering.controller;

import com.chartering.dto.IntakePasteCompanyComparison;
import com.chartering.dto.IntakePasteCompanyRequest;
import com.chartering.dto.IntakePasteCompanyResponse;
import com.chartering.dto.IntakePasteDraftResponse;
import com.chartering.dto.IntakePasteRequest;
import com.chartering.service.parser.IntakePasteService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Pasted text read into drafts, and a pasted company set against the record or accepted into it.
 * Reading writes nothing; each draft is saved through its own form. The feature overview is on IntakeReviewController.
 */
@RestController
@RequestMapping("/api/v1/intake")
@RequiredArgsConstructor
@Tag(name = "Intake",
        description = "Incoming mail read into cargoes and positions by the local model "
                + "(local deployments only)")
public class IntakePasteController {

    private final IntakePasteService paste;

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
}
