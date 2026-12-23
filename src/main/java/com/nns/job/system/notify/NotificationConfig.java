package com.nns.job.system.notify;

import com.nns.job.system.config.JobSystemProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSender;

@Slf4j
@Configuration
class NotificationConfig {

    /** Email when Spring Boot has made a mail sender (spring.mail.host is set); the log otherwise. */
    @Bean
    Notifier notifier(ObjectProvider<JavaMailSender> mailSender, JobSystemProperties properties) {
        JavaMailSender sender = mailSender.getIfAvailable();
        if (sender == null) {
            log.info("No mail server configured (spring.mail.host); run notifications are only logged");
            return new LogNotifier();
        }
        return new EmailNotifier(sender, properties.notification().from());
    }
}
