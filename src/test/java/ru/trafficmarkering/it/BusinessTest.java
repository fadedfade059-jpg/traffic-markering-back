package ru.trafficmarkering.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import ru.trafficmarkering.model.Role;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Бизнес-тест: приложение поднимается целиком (контроллеры, безопасность, сервисы, JPA, миграции Flyway)
 * на встроенном PostgreSQL и проверяется через HTTP API, как его видит фронт.
 *
 * <p>Контекст Spring один на все бизнес-тесты, база тоже одна: каждый тест заводит своих пользователей
 * с уникальной почтой ({@link #uniqueEmail}) и проверяет только свои данные, общие счётчики не сравнивает.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("it")
@Import(BusinessTestConfig.class)
public abstract class BusinessTest {

    public static final String SUPER_ADMIN_EMAIL = "boss@it.test";
    public static final String SERVICE_TOKEN = "it-service-token";

    private static final AtomicLong SEQ = new AtomicLong();
    private static final EmbeddedPostgres POSTGRES = startPostgres();

    @Autowired
    protected MockMvc mvc;

    @Autowired
    protected ObjectMapper json;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected BusinessTestConfig.RecordingEmailService emails;

    private static EmbeddedPostgres startPostgres() {
        // Бэк живёт в UTC (Main выставляет это при запуске), в тестах — так же
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        try {
            EmbeddedPostgres postgres = EmbeddedPostgres.builder().start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    postgres.close();
                } catch (IOException ignored) {
                    // база временная, процесс всё равно завершается
                }
            }));
            return postgres;
        } catch (IOException e) {
            throw new UncheckedIOException("Встроенный PostgreSQL не запустился", e);
        }
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl("postgres", "postgres"));
    }

    // ── Пользователи ────────────────────────────────────────────────────────────

    /** Почта, которой точно нет в базе */
    protected static String uniqueEmail(String prefix) {
        return prefix + "-" + SEQ.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 8) + "@it.test";
    }

    /** Зарегистрировать креатора и войти: вернёт JWT */
    protected String creator() {
        return register(uniqueEmail("creator"), "Креатор", Role.CREATOR, null);
    }

    /** Зарегистрировать заказчика и войти: вернёт JWT */
    protected String customer() {
        return register(uniqueEmail("customer"), "Заказчик", Role.CUSTOMER, null);
    }

    /** Регистрация по почте и вход по коду из письма, как на сайте */
    protected String register(String email, String name, Role role, String referralCode) {
        return register(email, name, role, referralCode, null);
    }

    protected String register(String email, String name, Role role, String referralCode, UUID trafficEventId) {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("email", email);
        body.put("name", name);
        body.put("role", role.name());
        if (referralCode != null) {
            body.put("referralCode", referralCode);
        }
        if (trafficEventId != null) {
            body.put("trafficEventId", trafficEventId);
        }
        call(post("/api/auth/register"), null, body).andExpect(status().isCreated());
        return verify(email);
    }

    /** Войти существующим пользователем (служебные роли, супер-админ) */
    protected String login(String email) {
        call(post("/api/auth/request-code"), null, Map.of("email", email)).andExpect(status().isOk());
        return verify(email);
    }

    protected String superAdmin() {
        // Код можно запросить раз в 30 секунд: второй вход в том же прогоне берёт токен из прошлого
        if (superAdminToken == null) {
            superAdminToken = login(SUPER_ADMIN_EMAIL);
        }
        return superAdminToken;
    }

    private static String superAdminToken;

    /**
     * Завести пользователя служебной роли (ADMIN, FINANCE_MANAGER) напрямую в базе и войти им:
     * через API такие роли выдаёт только супер-админ, а тестам нужен просто вход.
     */
    protected String staff(Role role) {
        String email = uniqueEmail(role.name().toLowerCase());
        jdbc.update("insert into users (username, name, role, created_at) values (?, ?, ?, now())",
                email, "Сотрудник", role.name());
        return login(email);
    }

    private String verify(String email) {
        String code = emails.lastCode(email);
        JsonNode response = read(call(post("/api/auth/verify"), null, Map.of("email", email, "code", code))
                .andExpect(status().isOk()));
        return response.get("token").asText();
    }

    // ── HTTP ────────────────────────────────────────────────────────────────────

    protected Resp call(MockHttpServletRequestBuilder request, String token, Object body) {
        try {
            if (token != null) {
                request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
            }
            if (body != null) {
                request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
            }
            return new Resp(mvc.perform(request));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected Resp getAs(String token, String url, Object... vars) {
        return call(get(url, vars), token, null);
    }

    protected Resp postAs(String token, Object body, String url, Object... vars) {
        return call(post(url, vars), token, body);
    }

    protected Resp putAs(String token, Object body, String url, Object... vars) {
        return call(put(url, vars), token, body);
    }

    protected Resp patchAs(String token, Object body, String url, Object... vars) {
        return call(patch(url, vars), token, body);
    }

    protected Resp deleteAs(String token, String url, Object... vars) {
        return call(delete(url, vars), token, null);
    }

    /** Тело ответа как JSON-дерево */
    protected JsonNode read(Resp result) {
        return result.json();
    }

    /** Ответ MockMvc без проверяемых исключений: тесты не обязаны объявлять throws Exception */
    protected final class Resp {

        private final ResultActions actions;

        private Resp(ResultActions actions) {
            this.actions = actions;
        }

        public Resp andExpect(ResultMatcher... matchers) {
            try {
                for (ResultMatcher matcher : matchers) {
                    actions.andExpect(matcher);
                }
                return this;
            } catch (AssertionError e) {
                throw new AssertionError(e.getMessage() + "\nТело ответа: " + body(), e);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        public MvcResult result() {
            return actions.andReturn();
        }

        public int status() {
            return result().getResponse().getStatus();
        }

        public String body() {
            try {
                return result().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        public JsonNode json() {
            try {
                byte[] body = result().getResponse().getContentAsByteArray();
                return body.length == 0 ? json.nullNode() : json.readTree(body);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
