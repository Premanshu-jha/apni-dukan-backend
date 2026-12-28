package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.SupportReports;
import in.apnidukan.helpdesk.domain.SupportTopic;
import in.apnidukan.helpdesk.domain.TicketSource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** {@link SupportReports}: written into the support chat as "Problem with a salon". */
@Component
class ChatReports implements SupportReports {

    private final SupportChat chat;

    ChatReports(SupportChat chat) {
        this.chat = chat;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void fromCustomer(UUID userId, UUID id, String text, String about) {
        chat.write(userId, new SupportChat.Message(TicketSource.CUSTOMER, id, text, List.of(),
                SupportTopic.SALON_PROBLEM, null, about, false));
    }
}
