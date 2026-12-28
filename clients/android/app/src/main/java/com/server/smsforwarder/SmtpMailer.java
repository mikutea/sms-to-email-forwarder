package com.server.smsforwarder;

import com.sun.mail.smtp.SMTPMessage;
import com.sun.mail.smtp.SMTPSendFailedException;
import com.sun.mail.smtp.SMTPTransport;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Properties;

import javax.mail.Authenticator;
import javax.mail.Message;
import javax.mail.MessagingException;
import javax.mail.PasswordAuthentication;
import javax.mail.Session;
import javax.mail.URLName;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeBodyPart;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;

final class SmtpMailer {
    private SmtpMailer() {
    }

    interface Progress {
        void checkActive();
        void submitting();
        void accepted(List<String> recipients);
    }

    private static final Progress DIRECT_TEST = new Progress() {
        @Override public void checkActive() { }
        @Override public void submitting() { }
        @Override public void accepted(List<String> recipients) { }
    };

    static void send(AppConfig config, QueueItem item) throws MessagingException {
        send(config.primaryProfile(), item);
    }

    static void send(SmtpProfile profile, QueueItem item) throws MessagingException {
        send(profile, item, DIRECT_TEST);
    }

    static void send(SmtpProfile profile, QueueItem item, Progress progress) throws MessagingException {
        Properties properties = new Properties();
        properties.put("mail.smtp.host", profile.host);
        properties.put("mail.smtp.port", Integer.toString(profile.port));
        properties.put("mail.smtp.auth", "true");
        properties.put("mail.smtp.connectiontimeout", "20000");
        properties.put("mail.smtp.timeout", "30000");
        properties.put("mail.smtp.writetimeout", "30000");
        properties.put("mail.smtp.ssl.checkserveridentity", "true");
        properties.put("mail.smtp.quitwait", "false");

        if (AppConfig.SECURITY_SSL_TLS.equals(profile.security)) {
            properties.put("mail.smtp.ssl.enable", "true");
        } else {
            properties.put("mail.smtp.starttls.enable", "true");
            properties.put("mail.smtp.starttls.required", "true");
        }

        Session session = Session.getInstance(properties, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(profile.username, profile.password);
            }
        });
        session.setDebug(false);

        MimeMessage message = createMessage(session, profile, item);
        SubmissionTransport transport = new SubmissionTransport(session, progress);
        try {
            try {
                transport.connect(profile.host, profile.port, profile.username, profile.password);
            } catch (MessagingException error) {
                throw SmtpStageException.connect(error);
            }
            transport.submit(message, profile.recipients());
        } finally {
            // isConnected() sends NOOP. No extra round trip belongs between DATA and the
            // local receipt. Even a broken QUIT must not change the recorded result.
            try {
                transport.close();
            } catch (MessagingException | RuntimeException ignored) {
                // submit() already reported the definitive outcome, if any.
            }
        }
    }

    static final class SubmissionTransport extends SMTPTransport {
        private final Progress progress;
        private boolean awaitingReply;

        SubmissionTransport(Session session, Progress progress) {
            super(session, new URLName("smtp", null, -1, null, null, null));
            this.progress = progress;
        }

        @Override
        protected OutputStream data() throws MessagingException {
            progress.checkActive();
            return super.data();
        }

        @Override
        protected void finishData() throws IOException, MessagingException {
            // The final dot permits acceptance. A crash from here until the receipt is
            // durably stored leaves an explicit, recoverable unknown outcome.
            progress.submitting();
            awaitingReply = true;
            super.finishData();
            awaitingReply = false;
        }

        void submit(MimeMessage message, List<String> recipients) throws MessagingException {
            progress.checkActive();
            try {
                sendMessage(message, message.getAllRecipients());
            } catch (MessagingException error) {
                if (awaitingReply && !explicitRejection(error)) {
                    throw SmtpStageException.finalReplyLost(error);
                }
                // With partial delivery JavaMail signals the failed RCPTs by throwing
                // *after* a successful DATA. Only validSent is an acceptance receipt.
                List<String> accepted = SmtpFailure.acceptedRecipients(error);
                if (!accepted.isEmpty()) progress.accepted(accepted);
                throw SmtpStageException.rejected(error);
            }
            progress.accepted(recipients);
        }

        private static boolean explicitRejection(MessagingException error) {
            if (!(error instanceof SMTPSendFailedException)) return false;
            SMTPSendFailedException failure = (SMTPSendFailedException) error;
            return ".".equals(failure.getCommand())
                    && failure.getReturnCode() >= 400 && failure.getReturnCode() < 600;
        }
    }

    static MimeMessage createMessage(Session session, SmtpProfile profile, QueueItem item)
            throws MessagingException {
        MailcapSupport.ensureInstalled();
        MimeMessage message = new StableIdMimeMessage(session, item.id);
        message.setFrom(new InternetAddress(profile.fromAddress));
        for (String recipient : profile.recipients()) {
            message.addRecipient(Message.RecipientType.TO, new InternetAddress(recipient));
        }
        message.setSentDate(new Date());
        EmailFormatter.Content content = EmailFormatter.format(item);
        message.setSubject(content.subject, StandardCharsets.UTF_8.name());
        MimeBodyPart plainPart = new MimeBodyPart();
        plainPart.setText(content.plainText, StandardCharsets.UTF_8.name());
        MimeBodyPart htmlPart = new MimeBodyPart();
        htmlPart.setContent(content.html, "text/html; charset=UTF-8");
        MimeMultipart alternatives = new MimeMultipart("alternative");
        alternatives.addBodyPart(plainPart);
        alternatives.addBodyPart(htmlPart);
        message.setContent(alternatives);
        message.setHeader("X-SMS-Forwarder-Version", BuildConfig.VERSION_NAME);
        message.setHeader("X-SMS-Forwarder-ID", item.id);
        return message;
    }

    private static final class StableIdMimeMessage extends SMTPMessage {
        private final String stableId;

        StableIdMimeMessage(Session session, String stableId) {
            super(session);
            setSendPartial(true);
            this.stableId = stableId.replaceAll("[^A-Za-z0-9._-]", "");
        }

        @Override
        protected void updateMessageID() throws MessagingException {
            setHeader("Message-ID", "<sms-forwarder-" + stableId + "@device.local>");
        }
    }
}
