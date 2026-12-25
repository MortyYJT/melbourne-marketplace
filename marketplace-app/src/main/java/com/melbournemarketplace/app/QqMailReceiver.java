package com.melbournemarketplace.app;

import com.melbournemarketplace.app.EmailDispatch.Verdict;
import com.melbournemarketplace.user.UserAccounts;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "marketplace.email.drain.enabled", havingValue = "true")
@Conditional(QqMailReceiver.Configured.class)
final class QqMailReceiver implements EmailReceiver {
    static final class Configured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var env = context.getEnvironment();
            return "qq".equals(env.getProperty("marketplace.email.provider"))
                    && !env.getProperty("marketplace.email.qq.address", "").isBlank()
                    && !env.getProperty("marketplace.email.qq.code", "").isBlank();
        }
    }

    private final UserAccounts users;
    private final String address;
    private final String code;
    private final String origin;
    private final Session session;

    QqMailReceiver(UserAccounts users, @Value("${marketplace.email.qq.address}") String address,
                   @Value("${marketplace.email.qq.code}") String code, @Value("${marketplace.auth.origin}") String origin) {
        this.users = users;
        this.address = address;
        this.code = code;
        this.origin = origin;
        var settings = new Properties();
        // Keep the runtime hostname out of the generated Message-ID.
        settings.setProperty("mail.from", address);
        settings.setProperty("mail.smtp.auth", "true");
        settings.setProperty("mail.smtp.ssl.enable", "true");
        settings.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        settings.setProperty("mail.smtp.connectiontimeout", "3000");
        settings.setProperty("mail.smtp.timeout", "8000");
        settings.setProperty("mail.smtp.writetimeout", "8000");
        settings.setProperty("mail.smtp.quitwait", "false");
        session = Session.getInstance(settings);
    }

    @Override
    public Observation submit(Envelope envelope) {
        try {
            return submit(envelope, session.getTransport("smtp"));
        } catch (MessagingException unavailable) {
            return new Observation(envelope, Verdict.UNCERTAIN, null);
        }
    }

    Observation submit(Envelope envelope, Transport smtp) {
        Observation reply = null;
        try (smtp) {
            var mail = message(envelope);
            smtp.connect("smtp.qq.com", 465, address, code);
            reply = deliver(smtp, mail, envelope);
        } catch (MessagingException failure) {
            // A failed QUIT cannot revoke a reply to the preceding delivery.
            if (reply != null) return reply;
            var verdict = failure instanceof AuthenticationFailedException ? Verdict.PERMANENT_REFUSAL : Verdict.UNCERTAIN;
            return new Observation(envelope, verdict, null);
        }
        return reply;
    }

    MimeMessage message(Envelope envelope) throws MessagingException {
        var recipient = users.account(envelope.recipient()).orElseThrow().email();
        var mail = new MimeMessage(session);
        var sender = new InternetAddress(address, true);
        try {
            sender.setPersonal("墨尔本集市", StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException failure) {
            throw new MessagingException("Cannot encode the sender name", failure);
        }
        mail.setFrom(sender);
        mail.setRecipient(Message.RecipientType.TO, new InternetAddress(recipient, true));
        String summary = NotificationView.summary(envelope.node());
        mail.setSubject("Melbourne Marketplace | " + summary, "UTF-8");
        mail.setText(summary + "\nUpdates: " + envelope.members().size()
                + "\nSign in to check the latest status: " + origin + "/#notifications", "UTF-8");
        mail.saveChanges();
        return mail;
    }

    private static Observation deliver(Transport smtp, MimeMessage mail, Envelope envelope) {
        try {
            smtp.sendMessage(mail, mail.getAllRecipients());
            // SMTP has no Resend-style provider UUID. Record the submitted Message-ID only after acceptance.
            var reference = UUID.nameUUIDFromBytes(mail.getMessageID().getBytes(StandardCharsets.UTF_8));
            return new Observation(envelope, Verdict.ACCEPTED, reference);
        } catch (MessagingException failure) {
            int status = switch (failure) {
                case SMTPSendFailedException rejected -> rejected.getReturnCode();
                case SMTPAddressFailedException rejected -> rejected.getReturnCode();
                // Angus wraps a refusal of the sole RCPT TO in SendFailedException.
                case SendFailedException failed when failed.getNextException() instanceof SMTPAddressFailedException address
                        -> address.getReturnCode();
                default -> 0;
            };
            var verdict = switch (status / 100) {
                case 4 -> Verdict.TRANSIENT_REFUSAL;
                case 5 -> Verdict.PERMANENT_REFUSAL;
                default -> Verdict.UNCERTAIN;
            };
            return new Observation(envelope, verdict, null);
        }
    }

    @Override
    public List<Observation> lookup(String key, int attempt) {
        // QQ SMTP provides no status lookup. Do not replay ambiguous submissions.
        return List.of();
    }
}
