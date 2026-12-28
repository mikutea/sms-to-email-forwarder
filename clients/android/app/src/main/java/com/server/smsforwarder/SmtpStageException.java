package com.server.smsforwarder;

import javax.mail.MessagingException;

final class SmtpStageException extends MessagingException {
    private final String diagnosticStage;
    private final boolean uncertain;

    private SmtpStageException(String diagnosticStage, MessagingException cause, boolean uncertain) {
        super("SMTP stage failed: " + diagnosticStage, cause);
        this.diagnosticStage = diagnosticStage;
        this.uncertain = uncertain;
    }

    static SmtpStageException connect(MessagingException cause) {
        return new SmtpStageException("CONNECT-AUTH", cause, false);
    }

    static SmtpStageException send(MessagingException cause) {
        // A sender without a more precise protocol stage cannot rule out a lost final reply.
        return new SmtpStageException("SEND", cause, SmtpFailure.mayHaveSubmitted(cause));
    }

    static SmtpStageException rejected(MessagingException cause) {
        return new SmtpStageException("SEND", cause, false);
    }

    static SmtpStageException finalReplyLost(MessagingException cause) {
        return new SmtpStageException("DATA-ACK", cause, true);
    }

    boolean uncertain() {
        return uncertain;
    }

    String diagnosticStage() {
        return diagnosticStage;
    }
}
