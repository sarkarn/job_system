package io.github.sarkarn.kheya.notify;

import lombok.extern.slf4j.Slf4j;

/** Writes notifications to the log; used when no mail server is configured. */
@Slf4j
public class LogNotifier implements Notifier {

    @Override
    public void send(Notification notification) {
        log.info("Notification for {} recipient(s) (no mail server configured): {}", notification.to().size(),
                notification.subject());
    }
}
