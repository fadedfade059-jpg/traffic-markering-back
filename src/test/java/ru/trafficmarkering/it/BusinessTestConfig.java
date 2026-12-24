package ru.trafficmarkering.it;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import ru.trafficmarkering.service.email.EmailService;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Подмены внешних сервисов для бизнес-тестов: почта не уходит */
@TestConfiguration
public class BusinessTestConfig {

    @Bean
    @Primary
    public RecordingEmailService recordingEmailService() {
        return new RecordingEmailService();
    }

    /** Запоминает последнее письмо на каждый адрес, чтобы тест прочитал код входа */
    public static class RecordingEmailService implements EmailService {

        private static final Pattern CODE = Pattern.compile("(\\d{6})");

        private final Map<String, String> lastSubject = new ConcurrentHashMap<>();
        private final Map<String, String> lastSecurityEmail = new ConcurrentHashMap<>();

        @Override
        public void sendEmail(String to, String subject, String htmlBody) {
            lastSubject.put(to, subject);
        }

        @Override
        public void sendSecurityEmail(String to, String subject, String htmlBody) {
            lastSecurityEmail.put(to, htmlBody);
        }

        public String securityEmail(String address) {
            return lastSecurityEmail.get(address);
        }

        public String lastCode(String email) {
            String subject = lastSubject.get(email);
            if (subject == null) {
                throw new IllegalStateException("На " + email + " письмо не отправлялось");
            }
            Matcher matcher = CODE.matcher(subject);
            if (!matcher.find()) {
                throw new IllegalStateException("В письме на " + email + " нет кода: " + subject);
            }
            return matcher.group(1);
        }

        public boolean sentTo(String email) {
            return lastSubject.containsKey(email);
        }
    }
}
