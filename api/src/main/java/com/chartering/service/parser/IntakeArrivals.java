package com.chartering.service.parser;

import com.chartering.model.*;
import com.chartering.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Who told us: turning a parsed email or a board post into an {@link Arrival}, and finding the
 * firms behind an intake item. Split out of {@link IntakeService}, which still decides what an
 * arrival means.
 */
@Component
@RequiredArgsConstructor
class IntakeArrivals {

    private final IntakeItemSourceRepository itemSources;
    private final ParsedEmailRepository parsedEmails;
    private final CompanyStyleIntake styles;
    private final com.chartering.config.ParserProperties props;
    private final com.chartering.repository.CompanyRepository companies;
    private final com.chartering.repository.PersonRepository people;

    /**
     * What this parse was read out of, with the sender placed.
     *
     * <p>For mail the sync has already done the work: the envelope was matched against the
     * contacts table when the message landed, which beats any reading of the prose below it.
     * For a post there is no envelope, so the only firm named anywhere is the one that signed
     * it — matched the way the paste screen matches a signature, and left null when nothing on
     * file carries identity evidence for it. A null reporter is honest rather than broken: the
     * position is still worth filing, and it is precisely the case the {@code COMPANY_DETAILS}
     * question raised beside it exists to close.
     */
    Arrival arrivalOf(ParsedEmail parsed, CompanyStyleIntake.Reading signature) {
        if (parsed.getMailMessage() != null) return Arrival.of(parsed.getMailMessage());
        Company signer = signature.companyId() == null ? null
                : companies.findById(signature.companyId()).orElse(null);
        return Arrival.of(parsed.getFeedItem(), signature, signer, signerPerson(signer, signature));
    }

    /**
     * Which person at the firm signed it, where the block names one this desk already holds.
     *
     * <p>Only an exact full name, and only within the matched firm. A looser rule belongs on the
     * review screen, where a person can see both names — {@code IntakePasteService.compare}
     * offers a surname-and-initial suggestion and flags it as one. Guessing here would file a
     * cargo against the wrong colleague with nothing on any screen ever saying so.
     */
    Person signerPerson(Company company, CompanyStyleIntake.Reading signature) {
        if (company == null || signature.style() == null || signature.style().people().isEmpty()) {
            return null;
        }
        List<Person> onFile = people.findByCompanyIds(List.of(company.getId()));
        for (CompanyStyleReader.Person read : signature.style().people()) {
            if (read.fullName() == null) continue;
            for (Person p : onFile) {
                if (p.getFullName() != null
                        && p.getFullName().strip().equalsIgnoreCase(read.fullName().strip())) {
                    return p;
                }
            }
        }
        return null;
    }

    /**
     * The same, for the paths that start from a stored item rather than from a fresh parse.
     *
     * <p>A post's signature is read again here rather than stored on the row, and the reason is
     * the one this whole table follows: what is stored is what a reading <em>produced</em> — the
     * reporter on the position, the broker on the cargo — not the intermediate step. Reading a
     * signature costs no model call and no network, so keeping a second copy of it in step with
     * the first would be work with a bug in it and nothing bought.
     */
    Arrival arrivalOf(ParsedEmail parsed) {
        if (parsed.getMailMessage() != null) return Arrival.of(parsed.getMailMessage());
        return arrivalOf(parsed.getFeedItem());
    }

    /** A post's arrival from the post alone, for the paths that hold no parse row. */
    Arrival arrivalOf(FeedItem post) {
        CompanyStyleIntake.Reading signature = styles.read(cut(post.getText()), null);
        Company signer = signature.companyId() == null ? null
                : companies.findById(signature.companyId()).orElse(null);
        return Arrival.of(post, signature, signer, signerPerson(signer, signature));
    }

    /**
     * The text a parse was read out of, whichever door it came in through.
     *
     * <p><b>Cut to the same length the model was given</b>, which is not tidiness. What runs
     * past {@code maxBodyChars} on a mailed circular is a quoted chain, and a quoted chain
     * ends in somebody else's signature — often several, oldest last. Reading the whole body
     * would let a firm three replies down be proposed as the sender of this one, and the
     * queue would fill with questions about correspondents nobody wrote to. Cutting here also
     * keeps one promise worth keeping: the signature that is compared is inside the text the
     * model actually read.
     */
    String textOf(ParsedEmail parsed) {
        return cut(parsed.getMailMessage() != null
                ? parsed.getMailMessage().getBodyText()
                : (parsed.getFeedItem() == null ? null : parsed.getFeedItem().getText()));
    }

    String cut(String text) {
        int max = props.getMaxBodyChars();
        return text == null || text.length() <= max ? text : text.substring(0, max);
    }

    /**
     * Every arrival behind an item, newest first, one per parse; the item's own parse where it
     * predates the sources table.
     */
    List<Arrival> arrivalsOf(IntakeItem item) {
        List<Arrival> out = new ArrayList<>();
        List<Long> seen = new ArrayList<>();
        for (IntakeItemSource source : itemSources.forItem(item.getId())) {
            ParsedEmail p = source.getParsedEmail();
            if (p == null || seen.contains(p.getId())) continue;
            seen.add(p.getId());
            out.add(arrivalOf(p));
        }
        if (out.isEmpty()) out.add(arrivalOf(item.getParsedEmail()));
        return out;
    }

    /** Every firm behind an item, one entry each, with null for a sender the sync could not place. */
    List<Company> sendersOf(IntakeItem item) {
        List<Company> out = new ArrayList<>();
        List<Long> seen = new ArrayList<>();
        for (IntakeItemSource source : itemSources.forItem(item.getId())) {
            Company company = source.getReportedByCompany();
            Long id = company == null ? null : company.getId();
            if (seen.contains(id)) continue;
            seen.add(id);
            out.add(company);
        }
        // An item raised before sources were kept, or one whose only arrival could not be
        // placed: the question was still asked by somebody, and "nobody" is a value here.
        if (out.isEmpty()) out.add(senderOfParse(item.getParsedEmail()));
        return out;
    }

    /**
     * The firm behind a parse's mail, asked for without the mail.
     *
     * <p>Why not {@code companyOf(parsed.getMailMessage())}: that loads the whole message, body
     * and all, to read one foreign key, and the re-weigh timer asks for it on every waiting item
     * every few minutes. The parse's id is already to hand, so the query goes straight to the
     * company and the bodies stay where they are. A parse with no message (a board post) or a
     * sender the sync could not place answers null, as it always has.
     */
    Company senderOfParse(ParsedEmail parsed) {
        if (parsed == null) return null;
        return parsedEmails.senderOf(parsed.getId()).orElse(null);
    }

    List<Long> senderIdsOf(IntakeItem item) {
        return sendersOf(item).stream().map(c -> c == null ? null : c.getId()).toList();
    }

    static Company companyOf(MailMessage message) {
        return message == null ? null : message.getCompany();
    }

    /**
     * The firm an arrival is from, as an id.
     *
     * <p>Out of the mail that is the envelope the sync resolved; off a board it is the
     * signature block. Both answer "who is telling us this", which is what a settled decision
     * is scoped to — that one broker is wrong about a bale says nothing about what the next
     * one reports, and a board post is a correspondent like any other.
     */
    static Long companyIdOf(Arrival arrival) {
        Company company = arrival == null ? null : arrival.company();
        return company == null ? null : company.getId();
    }

    static Long companyIdOf(MailMessage message) {
        Company company = companyOf(message);
        return company == null ? null : company.getId();
    }
}
