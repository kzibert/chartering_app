package com.chartering.service;

import com.chartering.dto.CampaignRecipientRequest;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Who a circular run actually goes to: duplicates, blanks and excluded addresses removed,
 * and the wording that says why somebody was left out. Pure functions over the requested
 * list, split out of EmailCampaignService so the service holds the run itself.
 */
final class CampaignRecipients {

    private CampaignRecipients() {
    }

    /**
     * Split recipients on a blocklist of addresses. Matched on the address itself rather
     * than contactId, so a hand-typed or edited row in a list is caught too.
     *
     * <p>The dropped ones are handed back rather than discarded: history records who was
     * skipped and why, which is the question you ask when a circular has to be re-sent.
     *
     * <p>Called once per reason rather than against one merged set, because the reasons are
     * recorded separately — "the address is dead" and "they are off the circular" send the
     * reader somewhere completely different when they ask why a broker never heard from us.
     */
    static Split dropByAddress(List<CampaignRecipientRequest> input, Set<String> blocked) {
        if (blocked.isEmpty()) return new Split(input, List.of());
        List<CampaignRecipientRequest> kept = new ArrayList<>();
        List<CampaignRecipientRequest> dropped = new ArrayList<>();
        for (CampaignRecipientRequest r : input) {
            (blocked.contains(r.getEmail().trim().toLowerCase(Locale.ROOT)) ? dropped : kept).add(r);
        }
        return new Split(kept, dropped);
    }

    /**
     * Why nothing is left to send to. Worth naming the reason: "no valid recipients" in
     * front of a list the user can see is full of addresses reads as a bug, whereas
     * "every one of them is flagged not for circ" tells them exactly which flag to go
     * and look at.
     */
    static String emptyAfterFiltering(int dead, int notForCirc, int leftCompany) {
        if (dead == 0 && notForCirc == 0 && leftCompany == 0) {
            return "No valid recipients left after removing duplicates and blanks.";
        }
        return "No valid recipients left: " + whyNobodyLeft(dead, notForCirc, leftCompany);
    }

    /**
     * The reason clause on its own, so both "cannot start" and "cannot resume" can use it.
     *
     * <p>Every reason that actually applied is named, and none is folded into another. A
     * user told "every address is flagged as not working" when the truth is that the two
     * people concerned have left the company would go looking at mailboxes instead of at
     * the People tab.
     */
    static String whyNobodyLeft(int dead, int notForCirc, int leftCompany) {
        List<String> reasons = new ArrayList<>();
        if (dead > 0) {
            reasons.add("%d flagged as not working".formatted(dead));
        }
        if (notForCirc > 0) {
            reasons.add("%d flagged as not for circ".formatted(notForCirc));
        }
        if (leftCompany > 0) {
            reasons.add("%d belonging to somebody who has left the company".formatted(leftCompany));
        }
        return switch (reasons.size()) {
            case 1 -> "every remaining address is " + soleReason(dead, notForCirc);
            case 2 -> String.join(" and ", reasons) + ".";
            default -> String.join(", ", reasons.subList(0, reasons.size() - 1))
                    + " and " + reasons.get(reasons.size() - 1) + ".";
        };
    }

    /** Reads better than "1 flagged as..." when only one reason applied at all. */
    private static String soleReason(int dead, int notForCirc) {
        if (dead > 0) return "flagged as not working.";
        return notForCirc > 0
                ? "flagged as not for circ."
                : "on file for somebody who has left the company.";
    }

    /** Keep the first occurrence of each address, case-insensitively. */
    static Split dedupe(List<CampaignRecipientRequest> input) {
        Set<String> seen = new LinkedHashSet<>();
        List<CampaignRecipientRequest> kept = new ArrayList<>();
        List<CampaignRecipientRequest> dropped = new ArrayList<>();
        for (CampaignRecipientRequest r : input) {
            if (r == null || r.getEmail() == null || r.getEmail().isBlank()) {
                continue;
            }
            (seen.add(r.getEmail().trim().toLowerCase(Locale.ROOT)) ? kept : dropped).add(r);
        }
        return new Split(kept, dropped);
    }

    /** Recipients that survived a filter, and the ones it removed. */
    record Split(List<CampaignRecipientRequest> kept, List<CampaignRecipientRequest> dropped) {
    }

    static CampaignRecipientRequest withEmail(CampaignRecipientRequest src, String email) {
        return new CampaignRecipientRequest(email, src.getContactId(), src.getGreetingName(),
                src.getPersonName(), src.getTitle(), src.getCompanyName());
    }

    static CampaignRecipientRequest previewRecipient(String email) {
        return new CampaignRecipientRequest(email, null, "Sirs", "Sample Recipient", "Mr", "Sample Company Ltd");
    }

    static String describe(CampaignRecipientRequest r) {
        String who = r.getPersonName() != null && !r.getPersonName().isBlank() ? r.getPersonName() : "-";
        String co = r.getCompanyName() != null && !r.getCompanyName().isBlank() ? r.getCompanyName() : "-";
        return "%s / %s".formatted(who, co);
    }
}
