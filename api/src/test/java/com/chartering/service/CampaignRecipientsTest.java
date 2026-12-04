package com.chartering.service;

import com.chartering.dto.CampaignRecipientRequest;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class CampaignRecipientsTest {

    private static CampaignRecipientRequest to(String email) {
        return new CampaignRecipientRequest(email, null, null, null, null, null);
    }

    private static List<String> emails(List<CampaignRecipientRequest> list) {
        return list.stream().map(CampaignRecipientRequest::getEmail).toList();
    }

    @Test
    void dedupeKeepsTheFirstOfEachAddressAndSkipsBlanks() {
        CampaignRecipients.Split split = CampaignRecipients.dedupe(Arrays.asList(
                to("Ops@Desk.example"), to(" "), null, to("ops@desk.example "), to("cargo@desk.example")));

        assertThat(emails(split.kept())).containsExactly("Ops@Desk.example", "cargo@desk.example");
        assertThat(emails(split.dropped())).containsExactly("ops@desk.example ");
    }

    @Test
    void dropByAddressMatchesTheBlockedSetCaseInsensitively() {
        CampaignRecipients.Split split = CampaignRecipients.dropByAddress(
                List.of(to(" Dead@Desk.example"), to("live@desk.example")), Set.of("dead@desk.example"));

        assertThat(emails(split.kept())).containsExactly("live@desk.example");
        assertThat(emails(split.dropped())).containsExactly(" Dead@Desk.example");
    }

    @Test
    void theEmptyListIsExplainedByEveryReasonThatApplied() {
        assertThat(CampaignRecipients.emptyAfterFiltering(0, 0, 0))
                .isEqualTo("No valid recipients left after removing duplicates and blanks.");
        assertThat(CampaignRecipients.whyNobodyLeft(2, 0, 0))
                .isEqualTo("every remaining address is flagged as not working.");
        assertThat(CampaignRecipients.whyNobodyLeft(0, 0, 1))
                .isEqualTo("every remaining address is on file for somebody who has left the company.");
        assertThat(CampaignRecipients.whyNobodyLeft(1, 3, 0))
                .isEqualTo("1 flagged as not working and 3 flagged as not for circ.");
        assertThat(CampaignRecipients.whyNobodyLeft(1, 2, 3))
                .isEqualTo("1 flagged as not working, 2 flagged as not for circ and "
                        + "3 belonging to somebody who has left the company.");
    }
}
