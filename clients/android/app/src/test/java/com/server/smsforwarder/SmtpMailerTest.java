package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import javax.mail.BodyPart;
import javax.mail.MessagingException;
import javax.mail.Session;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;

public final class SmtpMailerTest {
    @Test
    public void rejectedRecipientStillSendsDataAndRecordsOnlyTheAcceptedAddressBeforeQuit()
            throws Exception {
        for (boolean firstRejected : new boolean[]{true, false}) {
            String rcpt = firstRejected ? "550 rejected\r\n250 ok\r\n" : "250 ok\r\n550 rejected\r\n";
            Transcript exchange = new Transcript(rcpt + "354 body\r\n250 accepted\r\n221 bye\r\n");
            MessagingException failure = exchange.deliver();
            assertEquals("ADDRESS", SmtpFailure.diagnosticCode(failure));
            assertFalse(SmtpFailure.mayHaveSubmitted(failure));
            assertEquals(Collections.singletonList(firstRejected ? "two@example.invalid" : "one@example.invalid"),
                    exchange.accepted);
            assertEquals(1, exchange.submissions);
            assertEquals(2, exchange.commands().split("RCPT TO:", -1).length - 1);
            assertTrue(exchange.commands().contains("\r\nDATA\r\n"));
            assertTrue(exchange.commands().contains("Message-ID: <sms-forwarder-mail-test@device.local>"));
            assertTrue(exchange.commands().contains("\r\nQUIT\r\n"));
            assertFalse(exchange.commands().contains("\r\nNOOP\r\n"));
        }
    }

    @Test
    public void fullAcceptancePersistsBothRecipientsAndDoesNotWaitForQuit() throws Exception {
        Transcript exchange = new Transcript("250 ok\r\n250 ok\r\n354 body\r\n250 accepted\r\n");
        assertEquals(null, exchange.deliver());
        assertEquals(2, exchange.accepted.size());
        assertEquals(1, exchange.submissions);
    }

    @Test
    public void missingFinalResponseIsUncertainButEarlierFailuresAndNegativeRepliesAreDefinite()
            throws Exception {
        String acceptedRcpt = "250 ok\r\n250 ok\r\n";
        for (String replies : new String[]{acceptedRcpt, "550 refused\r\n250 ok\r\n"}) {
            Transcript lost = new Transcript(replies + "354 body\r\n");
            MessagingException unknown = lost.deliver();
            assertTrue(SmtpFailure.mayHaveSubmitted(unknown));
            assertTrue(SmtpFailure.describeForRecord(unknown).contains("DATA-ACK"));
            assertTrue(SmtpFailure.describeForRecord(unknown).contains("重复"));
            assertEquals(1, lost.submissions);
            assertTrue(lost.accepted.isEmpty());
        }

        Transcript refused = new Transcript(acceptedRcpt + "354 body\r\n550 no\r\n250 reset\r\n");
        assertFalse(SmtpFailure.mayHaveSubmitted(refused.deliver()));
        assertEquals(1, refused.submissions);
        assertTrue(refused.accepted.isEmpty());

        for (String replies : new String[]{acceptedRcpt, "550 no\r\n550 no\r\n250 reset\r\n"}) {
            Transcript early = new Transcript(replies);
            MessagingException failure = early.deliver();
            if (failure == null) fail("Expected pre-commit failure");
            assertFalse(SmtpFailure.mayHaveSubmitted(failure));
            assertEquals(0, early.submissions);
            assertTrue(early.accepted.isEmpty());
        }
    }

    /** JavaMail talks only to scripted byte streams. No network, login or real mailbox. */
    private static final class Transcript extends Socket implements SmtpMailer.Progress {
        private final InputStream replies;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final List<String> accepted = new ArrayList<>();
        private int submissions;

        Transcript(String replies) {
            this.replies = new ByteArrayInputStream(
                    ("220 unit.invalid\r\n250 hello\r\n250 sender\r\n" + replies)
                            .getBytes(StandardCharsets.US_ASCII));
        }

        @Override public InetAddress getInetAddress() { return InetAddress.getLoopbackAddress(); }
        @Override public int getPort() { return 25; }
        @Override public InputStream getInputStream() { return replies; }
        @Override public OutputStream getOutputStream() { return output; }
        @Override public void connect(SocketAddress address) { fail("Unexpected network access"); }
        @Override public void connect(SocketAddress address, int timeout) { fail("Unexpected network access"); }
        @Override public void checkActive() { }

        @Override
        public void submitting() {
            assertFalse(commands().contains("\r\n.\r\n"));
            submissions++;
        }

        @Override
        public void accepted(List<String> recipients) {
            assertTrue(commands().contains("\r\n.\r\n"));
            assertFalse(commands().contains("\r\nQUIT\r\n"));
            accepted.addAll(recipients);
        }

        String commands() {
            return new String(output.toByteArray(), StandardCharsets.US_ASCII);
        }

        MessagingException deliver() throws Exception {
            Properties props = new Properties();
            props.put("mail.smtp.localhost", "unit.invalid");
            props.put("mail.host", "unit.invalid");
            props.put("mail.smtp.quitwait", "false");
            Session session = Session.getInstance(props);
            SmtpProfile profile = new SmtpProfile(
                    "主通道", "unit.invalid", 465, AppConfig.SECURITY_SSL_TLS, "fixture", "",
                    "from@example.invalid", "one@example.invalid,two@example.invalid;one@example.invalid");
            QueueItem item = new QueueItem("mail-test", QueueItem.KIND_TEST, 1_700_000_000_000L,
                    "synthetic", "synthetic content", -1, 0);
            MimeMessage message = SmtpMailer.createMessage(session, profile, item);
            try (SmtpMailer.SubmissionTransport transport =
                         new SmtpMailer.SubmissionTransport(session, this)) {
                transport.connect(this);
                transport.submit(message, profile.recipients());
            } catch (MessagingException failure) {
                return failure;
            }
            return null;
        }
    }

    @Test
    public void buildsMultipartAlternativeWithStableHeaders() throws Exception {
        SmtpProfile profile = new SmtpProfile(
                "主通道", "smtp.example.com", 465, AppConfig.SECURITY_SSL_TLS,
                "sender@example.com", "test-password", "sender@example.com",
                "one@example.com,two@example.com");
        QueueItem item = new QueueItem(
                "stable-test-id", QueueItem.KIND_SMS, 1_700_000_000_000L,
                "10086", "验证码 123456", 0, 0);

        MimeMessage message = SmtpMailer.createMessage(
                Session.getInstance(new Properties()), profile, item);
        message.saveChanges();

        assertEquals("[雁笺短信] 10086", message.getSubject());
        assertEquals("stable-test-id", message.getHeader("X-SMS-Forwarder-ID", null));
        assertEquals(2, message.getAllRecipients().length);
        assertTrue(message.getContentType().startsWith("multipart/alternative"));

        MimeMultipart multipart = (MimeMultipart) message.getContent();
        assertEquals(2, multipart.getCount());
        BodyPart plain = multipart.getBodyPart(0);
        BodyPart html = multipart.getBodyPart(1);
        assertTrue(plain.getContentType().startsWith("text/plain"));
        assertTrue(html.getContentType().startsWith("text/html"));
        assertTrue(html.getContent().toString().contains("验证码 123456"));
    }
}
