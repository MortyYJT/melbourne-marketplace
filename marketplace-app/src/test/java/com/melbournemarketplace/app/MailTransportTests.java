package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.user.UserAccounts;
import com.melbournemarketplace.app.EmailDispatch.Verdict;
import com.melbournemarketplace.app.EmailReceiver.Envelope;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MailTransportTests {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(ResendReceiver.class, QqMailReceiver.class)
            .withBean(UserAccounts.class, () -> mock(UserAccounts.class))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withPropertyValues("marketplace.auth.origin=https://market.example",
                    "marketplace.email.from=sender@example.org", "marketplace.email.token=placeholder");

    @Test
    void qqRequiresExplicitSelectionAndSeparateCredentials() {
        var qq = context.withPropertyValues("marketplace.email.provider=qq",
                "marketplace.email.qq.address=sender@qq.com");
        qq.withPropertyValues("marketplace.email.qq.code=placeholder")
                .run(c -> assertThat(c).doesNotHaveBean(EmailReceiver.class));
        var enabled = qq.withPropertyValues("marketplace.email.drain.enabled=true");
        enabled.run(c -> assertThat(c).doesNotHaveBean(EmailReceiver.class));
        enabled.withPropertyValues("marketplace.email.qq.code=placeholder").run(c -> {
            assertThat(c).hasSingleBean(EmailReceiver.class);
            assertThat(c).hasSingleBean(QqMailReceiver.class);
        });
    }

    @Test
    void existingResendConfigurationStillWorksAndUnknownProvidersStayOff() {
        var enabled = context.withPropertyValues("marketplace.email.drain.enabled=true");
        enabled.run(c -> assertThat(c).hasSingleBean(ResendReceiver.class));
        enabled.withPropertyValues("marketplace.email.provider=other")
                .run(c -> assertThat(c).doesNotHaveBean(EmailReceiver.class));
    }

    @Test
    void smtpRequiresAcceptanceAndNeverReplaysAnAmbiguousSubmission() throws Exception {
        var users = mock(UserAccounts.class);
        var recipient = UUID.randomUUID();
        var account = new UserAccounts.Account(recipient, "Member", "buyer@example.org", null);
        when(users.account(recipient)).thenReturn(Optional.of(account));
        var receiver = new QqMailReceiver(users, "sender@example.org", "placeholder", "https://market.example");
        var envelope = new Envelope("event", 1, recipient, "N01", null, List.of(UUID.randomUUID()));
        var message = receiver.message(envelope);
        var bytes = new ByteArrayOutputStream();
        message.writeTo(bytes);
        var received = new MimeMessage(message.getSession(), new ByteArrayInputStream(bytes.toByteArray()));
        var sender = (InternetAddress) received.getFrom()[0];
        assertThat(received.getMessageID()).endsWith("@example.org>");
        assertThat(sender.getPersonal()).isEqualTo("墨尔本集市");
        assertThat(sender.getAddress()).isEqualTo("sender@example.org");
        assertThat(message.getAllRecipients()).containsExactly(new InternetAddress(account.email()));
        assertThat(message.getContent().toString()).contains("https://market.example/#notifications")
                .doesNotContain(recipient.toString(), account.displayName(), "placeholder");
        var smtp = mock(Transport.class);
        doThrow(new MessagingException("QUIT timed out")).when(smtp).close();
        var success = receiver.submit(envelope, smtp);
        assertThat(success.verdict()).isEqualTo(Verdict.ACCEPTED);
        assertThat(success.reference()).isNotNull();

        var address = new InternetAddress(account.email());
        var busy = new SMTPAddressFailedException(address, "RCPT TO", 450, "busy");
        var invalid = new SMTPAddressFailedException(address, "RCPT TO", 550, "invalid");
        doThrow(new SendFailedException("address refused", busy), invalid, new MessagingException("timeout"))
                .when(smtp).sendMessage(any(), any());
        for (var expected : List.of(Verdict.TRANSIENT_REFUSAL, Verdict.PERMANENT_REFUSAL, Verdict.UNCERTAIN)) {
            var result = receiver.submit(envelope, smtp);
            assertThat(result.verdict()).isEqualTo(expected);
            assertThat(result.reference()).isNull();
        }
        assertThat(receiver.lookup(envelope.key(), envelope.attempt())).isEmpty();
    }
}
