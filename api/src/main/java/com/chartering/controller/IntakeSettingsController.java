package com.chartering.controller;

import com.chartering.dto.CloudModelsResponse;
import com.chartering.dto.ParserSettingsRequest;
import com.chartering.dto.ParserSettingsResponse;
import com.chartering.service.ParserSettings;
import com.chartering.service.parser.EmailParserClient;
import com.chartering.service.parser.ParserAvailability;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Intake's parser settings: the sweep pacing, the local and cloud model addresses and names, the
 * few-shot experiment, and the reset to defaults. The feature overview is on IntakeReviewController.
 */
@RestController
@RequestMapping("/api/v1/intake")
@RequiredArgsConstructor
@Tag(name = "Intake",
        description = "Incoming mail read into cargoes and positions by the local model "
                + "(local deployments only)")
public class IntakeSettingsController {

    private final ParserAvailability availability;
    private final ParserSettings settings;
    private final EmailParserClient parserClient;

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
}
