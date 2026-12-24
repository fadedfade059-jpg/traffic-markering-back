package ru.trafficmarkering.service.email;

public interface EmailService {

    void sendEmail(String to, String subject, String htmlBody);

    /** Письмо с подтверждением действия. Не выводить содержимое в лог даже при отключённой доставке. */
    void sendSecurityEmail(String to, String subject, String htmlBody);
}
