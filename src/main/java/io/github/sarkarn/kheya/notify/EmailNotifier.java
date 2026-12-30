package io.github.sarkarn.kheya.notify;

import jakarta.mail.internet.MimeMessage;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;

/** Sends notifications by email. */
public class EmailNotifier implements Notifier {

    private final JavaMailSender mailSender;
    private final String from;

    public EmailNotifier(JavaMailSender mailSender, String from) {
        this.mailSender = mailSender;
        this.from = from;
    }

    @Override
    public void send(Notification notification) throws Exception {
        MimeMessage message = mailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, notification.attachment() != null, "UTF-8");
        helper.setFrom(from);
        helper.setTo(notification.to().toArray(String[]::new));
        helper.setSubject(notification.subject());
        helper.setText(notification.body(), false);
        if (notification.attachment() != null) {
            Notification.Attachment attachment = notification.attachment();
            helper.addAttachment(attachment.fileName(), new ByteArrayResource(attachment.content()),
                    attachment.contentType());
        }
        mailSender.send(message);
    }
}
