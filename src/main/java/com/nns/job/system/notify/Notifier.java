package com.nns.job.system.notify;

/** Delivers notifications. Email when spring.mail.host is set, the log otherwise. */
public interface Notifier {

    void send(Notification notification) throws Exception;
}
