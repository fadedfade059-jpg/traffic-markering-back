package ru.trafficmarkering.brand.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterAll;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import ru.trafficmarkering.brand.BrandService;
import ru.trafficmarkering.config.StudioProperties;
import ru.trafficmarkering.dto.campaign.*;
import ru.trafficmarkering.dto.social.*;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.studio.StudioProfile;
import ru.trafficmarkering.repository.StudioProfileRepository;
import ru.trafficmarkering.service.campaign.CampaignService;
import ru.trafficmarkering.service.campaign.CampaignTopicService;
import ru.trafficmarkering.service.delivery.DeliveryGuard;
import ru.trafficmarkering.service.social.*;
import ru.trafficmarkering.service.storage.FileStorage;
import ru.trafficmarkering.service.studio.telegram.TelegramClient;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static ru.trafficmarkering.brand.bot.BrandChat.*;

class BrandBotTest {
    private static final long CHAT = 144L, UID = 33L;
    private static final String C = uuid(), CH = uuid(), V = uuid(), J = uuid(), P = uuid(), ACC = uuid();
    private static final String Q = uuid();
    private static EmbeddedPostgres postgres;
    private static JdbcTemplate db;
    @BeforeAll static void startFixture() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
        db = new JdbcTemplate(postgres.getPostgresDatabase());
        db.execute("""
                create table users(id bigint primary key, role text);
                create table campaign(id uuid primary key,customer_id bigint,brand_accounts boolean);
                create table brand_character(id uuid primary key,campaign_id uuid);
                create table brand_task(id uuid primary key,campaign_id uuid,creator_id bigint,status text,created_at timestamptz,
                     expires_at timestamptz,reminded_at timestamptz);
                create table brand_post(task_id uuid);
                create table studio_profile(user_id bigint, telegram_id bigint);
                """);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V80__brand_telegram_delivery.sql"),
                new ClassPathResource("db/migration/V84__brand_drafts.sql"))
                .execute(postgres.getPostgresDatabase());
        db.update("insert into users values(?,'CUSTOMER')",UID);
        db.update("insert into campaign values(?,?,true)",campaign(),UID);
        db.update("insert into brand_character values(?,?)",UUID.fromString(CH),campaign());
        db.update("insert into studio_profile values(?,?)",UID,CHAT);
    }
    @AfterAll static void closeFixture() throws Exception { if (postgres!=null) postgres.close(); }

    private static final String URL = "https://example.test/a";
    private static String uuid() { return UUID.randomUUID().toString(); }
    private static UUID campaign() { return UUID.fromString(C); }

    private final User owner = User.builder().username("tester").role(Role.CREATOR).id(UID).build();
    private final ObjectMapper json = new ObjectMapper();
    private final BrandService service = mock(BrandService.class);
    private final SocialVerificationService verification = mock(SocialVerificationService.class);
    private final SocialAccountService socialAccounts = mock(SocialAccountService.class);
    private final SocialIntegration integration = mock(SocialIntegration.class);
    private final CampaignService campaigns = mock(CampaignService.class);
    private final CampaignTopicService topics = mock(CampaignTopicService.class);
    private final CampaignDTO dto = mock(CampaignDTO.class);
    private final TelegramClient client = mock(TelegramClient.class);
    private final FileStorage storage = mock(FileStorage.class);
    private final StudioProfileRepository profiles = mock(StudioProfileRepository.class);
    private final BrandBatchQueue queue = new BrandBatchQueue(db,json);
    private final BrandFiles files = new BrandFiles(new StudioProperties(),storage,client,profiles,queue,service);
    private BrandBot bot = new BrandBot(client,json,service,
            new BrandCreator(integration,verification,socialAccounts,files),new BrandAdvertiser(files,campaigns,topics));
    private final Map<String,Object> character = new HashMap<>(Map.of(
            "id", CH,"name","Кира <3","bio","Описание","avatars",List.of(URL),"enabled",true,
            "rate",350,"chosen",5,"active",3,"available",21,"instructions","Правила & условия"));
    private final Map<String,Object> video = Map.of("id",V,"title","Пляж","characterId",CH,"enabled",true,"uses",1,"previewUrl",URL);
    private final Map<String,Object> job = new HashMap<>(Map.of(
            "id",J,"title","Пляж","characterId",CH,"videoId",V,"status","RESERVED",
            "rate",350,"cap",2000,"expiresAt",Instant.now().plusSeconds(86400).toString(),
            "downloadUrl",URL,"platforms",PLATFORMS));
    private final Map<String,Object> view = new HashMap<>();
    private volatile JsonNode markup;
    private volatile String html;
    private int messageId = 5;

    @BeforeEach void setup() {
        db.execute("truncate brand_task,brand_post,brand_bot_batch,brand_bot_draft");
        db.update("update users set role='CUSTOMER' where id=?",UID);
        ReflectionTestUtils.setField(files,"siteUrl","https://example.test");
        view.put("id",C);
        view.put("title","Мой оффер");
        view.put("platforms",PLATFORMS);
        view.put("characters",List.of(character));
        view.put("accounts",List.of(Map.of("id",ACC,"platform","TIKTOK","username","kira")));
        view.put("profiles",PLATFORMS.stream().map(platform -> Map.of(
                "id",P,"platform",platform,"characterId",CH,"username","kira")).toList());
        view.put("jobs",List.of(job));
        view.put("videos",List.of(video));
        view.put("pending",1);
        view.put("config",Map.of("cap",2000,"delay",0,"bonus",500,"goal",3,"rate",350,"free",20000,"minViews",20,"maxViews",100000));
        when(profiles.findByTelegramId(CHAT)).thenReturn(Optional.of(StudioProfile.builder().userId(UID).telegramId(CHAT).build()));
        when(service.campaigns(UID)).thenAnswer(inv -> List.of(Map.of("id",C,"title","Мой оффер","owner",owner.getRole()==Role.CUSTOMER)));
        when(service.view(UID,campaign())).thenReturn(view);
        when(service.action(eq(UID),eq(campaign()),anyString(),anyMap())).thenAnswer(inv -> {
            String op = inv.getArgument(2);
            if ("quote".equals(op)) return Map.of("quoteId",Q,"capturedAt",Instant.now().toString(),"views",5000L,"amount",1750L);
            if ("character".equals(op)) {
                Map<String,Object> args = inv.getArgument(3);
                if (args.containsKey("requestId")) character.put("requestId",args.get("requestId"));
            }
            if ("options".equals(op)) return Map.of("options",List.of(video),"hasMore",true);
            return view;
        });
        doAnswer(inv -> {
            html = inv.getArgument(2);
            markup = json.valueToTree((Object)inv.getArgument(3));
            return null;
        }).when(client).editMessage(eq(CHAT),eq(5L),anyString(),any());
        when(client.sendMessage(eq(CHAT),anyString(),any(),isNull())).thenAnswer(inv -> {
            html = inv.getArgument(1);
            if (html.contains("Есть брони"))
                assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            markup = json.valueToTree((Object)inv.getArgument(2));
            return null;
        });
    }

    @AfterEach void cleanup() {
        files.close();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    private void start() {
        assertThat(bot.message(owner,CHAT,"/brands","",json.createObjectNode())).isTrue();
        assertThat(html).contains("готовый контент");
    }

    private void select(String label) {
        for (JsonNode row : markup.path("inline_keyboard")) for (JsonNode button : row) {
            if (str(button,"text").contains(label) && button.has("callback_data")) {
                var data = str(button,"callback_data");
                assertThat(data.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSizeLessThanOrEqualTo(64);
                bot.callback(owner,callback(data,CHAT));
                return;
            }
        }
        fail("Кнопка %s не найдена в %s %s",label,html,markup);
    }

    private JsonNode callback(String data,long sender) {
        return json.valueToTree(Map.of("id","cb","data",data,"from", Map.of("id",sender),
                "message",Map.of("message_id",5,"chat",Map.of("id",CHAT,"type","private"),"reply_markup",markup)));
    }

    private void input(Map<String,Object> message) {
        var payload = new HashMap<>(message);
        payload.put("message_id",++messageId);
        assertThat(bot.message(owner,CHAT,"","",json.valueToTree(payload))).isTrue();
    }

    private void text(String text) { input(Map.of("text",text)); }

    @Test void creatorChoosesAllPlatformsThenConfirmsOnlyOneLink() {
        start();
        select("Мой оффер");
        assertThat(html).contains("Профили и контент","1 из 3","Кира &lt;3","активны за 7 дней 3").doesNotContain("среднее");
        select("Кира");
        assertThat(html).contains("Профиль бренда","Правила &amp; условия","Если контент создан с помощью ИИ");
        assertThat(markup.toString()).contains("Скачать аватар");
        select("Выбрать ролик");
        for (String p : PLATFORMS) select(label(p));
        select("Показать варианты");
        assertThat(html).contains("TikTok, Reels, Shorts","$3.50","$20.00","$5.00","24 часа","168 часов");
        assertThat(markup.toString()).contains("Превью","Взять ролик");
        select("Ещё варианты");
        verify(service).action(UID,campaign(),"options",Map.of("characterId",CH,"platforms",PLATFORMS,"offset",3));
        select("В начало списка");
        var oldBook = markup;
        select("Взять ролик");
        markup=oldBook;
        select("Взять ролик");
        assertThat(html).contains("Нужна ссылка");
        verify(service).action(UID,campaign(),"reserve",Map.of("characterId",CH,"platforms",PLATFORMS,"videoId",V));
        select("Я опубликовал · Reels");
        text("bad");
        assertThat(html).contains("ссылку");
        job.put("status","PUBLISHED");
        job.put("links",List.of(Map.of("platform","INSTAGRAM","url",URL,"views",5000,
                "publishedAt",Instant.now().minusSeconds(10).toString(),"opensAt",Instant.now().minusSeconds(5).toString(),
                "deadline",Instant.now().plusSeconds(3600).toString())));
        text(URL);
        verify(service).action(UID,campaign(),"publish",Map.of("jobId",J,"platform","INSTAGRAM","url",URL));
        select("Выбрать для оплаты");
        assertThat(html).contains("Reels","$17.50","Изменить выбор");
        when(service.action(UID,campaign(),"pay",Map.of("jobId",J,"platform","INSTAGRAM","quoteId",Q))).thenAnswer(inv -> {
            job.put("status","SUBMITTED");
            job.put("selectedPlatform","INSTAGRAM");
            job.put("views",5000);
            return view;
        });
        select("Зафиксировать и подать");
        verify(service).action(UID,campaign(),"quote",Map.of("jobId",J,"platform","INSTAGRAM"));
        verify(service).action(UID,campaign(),"pay",Map.of("jobId",J,"platform","INSTAGRAM","quoteId",Q));
        assertThat(html).contains("На модерации","5000");
        select("Мои задания");
        select("На модерации");
        job.put("status","REVIEW");
        select("Обновить");
        assertThat(html).contains("запись экрана");
    }

    @Test void verificationUsesExistingProfileServiceAndAllowsArchiving() {
        start();
        select("Мой оффер");
        select("Кира");
        select("Привязать аккаунт в соцсети");
        assertThat(html).contains("Для каждого профиля бренда нужен отдельный аккаунт");
        select("kira");
        verify(service).action(UID,campaign(),"bind",Map.of("characterId",CH,"accountId",ACC));
        select("Привязать аккаунт в соцсети");
        when(integration.scrape()).thenReturn(true);
        var account = mock(SocialAccountDTO.class);
        when(account.id()).thenReturn(UUID.fromString(ACC));
        var verifyCode = mock(SocialVerificationDTO.class);
        when(verifyCode.code()).thenReturn("OFFER-1111");
        when(verification.start("youtube","@kira")).thenAnswer(inv -> {
            assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal()).isEqualTo("tester");
            return verifyCode;
        });
        when(verification.confirm("youtube","@kira")).thenReturn(account);
        select("Подключить Shorts");
        text("@kira");
        assertThat(html).contains("OFFER-1111");
        select("Проверить и привязать");
        verify(verification).confirm("youtube","@kira");
        select("в архив");
        select("Архивировать");
        verify(service).action(UID,campaign(),"archive",Map.of("profileId",P));
        select("Кира");
        select("Привязать аккаунт в соцсети");
        when(integration.scrape()).thenReturn(false);
        when(socialAccounts.authorize("instagram")).thenReturn(new SocialAuthorizeResponseDTO("INSTAGRAM",URL));
        select("Подключить Reels");
        assertThat(markup.toString()).contains(URL);
    }

    @Test void unrelatedMessagesUntrustedCallbacksAndExpiredPayment() {
        assertThat(bot.message(owner,CHAT,"/help","",json.createObjectNode())).isFalse();
        assertThat(bot.message(owner,CHAT,"","",json.createObjectNode())).isFalse();
        start();
        bot.callback(owner,callback("ba:menu",45));
        bot.callback(owner,callback("ba:pay",CHAT));
        verify(client,times(2)).answerCallback("cb",INVALID);
        verify(service,never()).action(any(),any(),anyString(),anyMap());
        select("Мой оффер");
        job.put("status","PUBLISHED");
        job.put("links",List.of(Map.of("platform","TIKTOK","url",URL,
                "opensAt",Instant.now().minusSeconds(9).toString(),"deadline",Instant.now().minusSeconds(3).toString())));
        select("Мои задания");
        select("Выбрать ссылку");
        assertThat(markup.toString()).doesNotContain("Выбрать для оплаты");
    }

    private void customer() {
        owner.setRole(Role.CUSTOMER);
        when(campaigns.getById(campaign())).thenReturn(dto);
        when(dto.id()).thenReturn(campaign());
        when(dto.brandAccounts()).thenReturn(true);
        when(dto.customerId()).thenReturn(UID);
        when(dto.platforms()).thenReturn(PLATFORMS);
        when(dto.title()).thenReturn("Мой оффер");
        when(dto.status()).thenReturn("DRAFT");
        when(dto.statusDescription()).thenReturn("Черновик");
        when(dto.minPaidViews()).thenReturn(20L);
        when(dto.viewRegion()).thenReturn("CIS");
        when(dto.description()).thenReturn("Моё описание");
        when(dto.budgetKopecks()).thenReturn(5000L);
        when(dto.materials()).thenReturn(List.of());
        start();
    }

    @Test void advertiserCanCreateAndEditWithoutImplicitBudgetChanges() {
        customer();
        when(campaigns.create(any())).thenReturn(dto);
        select("Создать оффер");
        assertThat(html).contains("контент можно добавить позже");
        text("Тест\nОписание");
        verify(campaigns).create(argThat(req -> req.getBrandAccounts() && req.getBudgetKopecks()==null && req.getPlatforms().size()==3));
        select("Ставка");
        text("3,50");
        verify(campaigns).update(eq(campaign()),argThat(req -> Long.valueOf(350).equals(req.getRatePerThousandKopecks())
                && req.getViewRegion().name().equals("CIS") && req.getMinPaidViews()==20L && req.getBudgetKopecks()==5000L));
        select("Бюджет");
        text("1250.25");
        assertThat(html).contains("$1250.25");
        verify(campaigns,times(1)).update(any(),any());
        select("Подтвердить бюджет");
        verify(campaigns).update(eq(campaign()),argThat(req -> req.getBudgetKopecks()==125025L));
        select("Площадки");
        text("13");
        select("Тематика");
        text("TECH");
        select("Описание");
        text("Другое описание");
        select("Лимит, срок");
        text("35 24 10 5");
        verify(service).action(UID,campaign(),"settings",Map.of("cap",3500L,"delay","24","bonus",1000L,"goal","5"));
        select("Запустить оффер");
        verify(campaigns).updateStatus(eq(campaign()),any());
        assertThatThrownBy(() -> BrandAdvertiser.cents("-3")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void advertiserCharacterManagementAndStatistics() {
        customer();
        select("Мой оффер");
        assertThat(html).contains("Профили и контент");
        select("Добавить профиль");
        assertThat(html).contains("название бренда, продукта, игры");
        character.put("name","Обзоры игр");
        text("Обзоры игр");
        verify(service).action(UID,campaign(),"character",Map.of("name","Обзоры игр","requestId",character.get("requestId")));
        assertThat(html).contains("Профиль бренда","Обзоры игр");
        select("Загрузить позже");
        assertThat(html).contains("Профили и контент");
        verify(service,never()).action(any(),any(),eq("upload"),anyMap());
        select("Обзоры игр");
        select("Ставка");
        text("4.25");
        verify(service).action(UID,campaign(),"character",Map.of("id",CH,"rate",425L));
        select("Описание");
        text("Привет");
        select("Условия");
        text("Условия размещения");
        select("Примеры");
        text("Пример");
        select("Скрыть профиль");
        verify(service).action(UID,campaign(),"character",Map.of("id",CH,"enabled",false));
        select("Снять с выдачи");
        verify(service).action(UID,campaign(),"toggle",Map.of("videoId",V,"enabled",false));
        select("‹ Оффер");
        view.put("stats",List.of(Map.of("characterId",CH,"posts",5,"views",50,"average",10,
                "spent",50,"creators",2,"leaders",List.of(Map.of("name","Анна","views",40)))));
        select("Статистика");
        assertThat(html).contains("Анна","Среднее 10");
        select("30 дней");
        verify(service).action(UID,campaign(),"stats",Map.of("days",30));
    }

    @Test void uploadDestinationStaysLockedWhenAnEarlierReportIsOpened() {
        customer();
        String second = uuid();
        db.update("insert into brand_character values(?,?)",UUID.fromString(second),campaign());
        view.put("characters",List.of(character,Map.of("id",second,"name","Новости игр","enabled",true)));
        select("Мой оффер");
        select("Загрузить контент");
        JsonNode chooser = markup;
        select("Новости игр");
        assertThat(html).contains("Новости игр");
        input(Map.of("video",Map.of("file_id","new"),"caption","Трейлер"));
        JsonNode current = markup;
        markup = chooser;
        select("Кира");
        assertThat(html).contains("отмените текущую партию");
        markup = current;
        select("Проверить список");
        assertThat(html).contains("Новости игр","Трейлер").doesNotContain("Кира");
        var target = Action.parse(markup.path("inline_keyboard").get(0).get(0).path("callback_data").asText());
        assertThat(target.op()).isEqualTo("asend");
        assertThat(target.arg(1)).isEqualTo(second);
        assertThat(data("asend",C,second,50,999999)).hasSize(64);
        select("Отменить партию");
        verify(service,never()).action(any(),any(),eq("upload"),anyMap());
    }

    @Test void confirmedAlbumHasOneSummaryAndPreservesIndividualFailures() throws Exception {
        customer();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/put",exchange -> {
            try (exchange) {
                var content = exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(content.length>0 ? 200 : 400,-1);
            }
        });
        server.start();
        try {
            String put = "http://127.0.0.1:" + server.getAddress().getPort() + "/put";
            doAnswer(inv -> Files.writeString((Path)inv.getArgument(1),"fake")).when(client).download(anyString(),any(),anyLong());
            when(service.action(eq(UID),eq(campaign()),eq("upload"),anyMap()))
                    .thenReturn(Map.of("uploadUrl",put,"key","video-key"));
            when(service.action(eq(UID),eq(campaign()),eq("video"),anyMap()))
                    .thenReturn(Map.of("id",V)).thenThrow(new BrandService.DuplicateVideo(Map.of("id",V,"characterId",CH,"allowedPlatforms",PLATFORMS)));
            when(storage.presignUpload(anyString(),anyString(),anyString()))
                    .thenReturn(new FileStorage.PresignedUpload(put,"photo-key"));

            select("Мой оффер");
            select("Обложка");
            input(Map.of("photo",List.of(Map.of("file_id","small"),Map.of("file_id","large"))));
            verify(client).download(eq("large"),any(),anyLong());
            select("Кира");
            select("Аватар");
            input(Map.of("photo",List.of(Map.of("file_id","avatar"))));
            verify(service).action(UID,campaign(),"character",Map.of("id",CH,"avatarKeys",List.of("video-key")));
            select("Загрузить контент");
            input(Map.of("video",Map.of("file_id","v1"),"caption","Первый","media_group_id",1));
            input(Map.of("document",Map.of("file_id","v2","file_name","Повтор","mime_type","video/mp4"),"media_group_id",1));
            input(Map.of("video",Map.of("file_id","v3","file_size",999999999),"caption","Большой"));
            verify(client,never()).download(eq("v1"),any(),anyLong());
            select("Проверить список");
            assertThat(html).contains("Кира &lt;3","Первый","Повтор","Большой");
            select("Подтверждаю права");
            // Wait for two loopback PUTs even under concurrent Maven/coverage load.
            // The production deadline is unchanged. Assert exactly one receipt for the whole batch.
            verify(client,timeout(20000)).sendMessage(eq(CHAT),contains("Загружено: 1 · дубли: 1 · ошибки: 1"),any(),isNull());
            verify(client,times(1)).sendMessage(eq(CHAT),contains("Загружено:"),any(),isNull());
            verify(client).sendMessage(eq(CHAT),contains("дубль "+V.substring(0,8)+" · "+CH.substring(0,8)),any(),isNull());
            verify(service).action(UID,campaign(),"video",Map.of("key","video-key","characterId",CH,"title","Первый","allowedPlatforms",PLATFORMS));
            select("Загрузить для другого профиля");
            assertThat(html).contains("Для какого профиля загрузить ролики");
            verify(client,never()).download(eq("v3"),any(),anyLong());
        } finally {
            server.stop(0);
        }
    }

    @Test void inspectionAndFallbackRecordingKeepOriginalPlatform() throws Exception {
        start();
        job.put("status","INSPECTION");
        job.put("expiresAt",Instant.now().minusSeconds(10).toString());
        select("Мой оффер");
        select("Мои задания");
        select("Проверка публикации");
        assertThat(markup.toString()).contains("Я опубликовал").doesNotContain("Скачать исходник");
        job.put("status","REVIEW");
        job.put("selectedPlatform","TIKTOK");
        select("Обновить");
        select("Приложить запись экрана");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/put",exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200,-1);
            }
        });
        server.start();
        try {
            String put = "http://127.0.0.1:" + server.getAddress().getPort() + "/put";
            when(service.action(UID,campaign(),"recording",Map.of("jobId",J,"platform","TIKTOK","contentType","video/mp4")))
                    .thenReturn(Map.of("uploadUrl",put,"key","stats-recordings/proof.mp4"));
            doAnswer(inv -> Files.writeString((Path)inv.getArgument(1),"fake")).when(client).download(anyString(),any(),anyLong());
            input(Map.of("video",Map.of("file_id","recording"),"caption","1234"));
            verify(service).action(UID,campaign(),"pay",Map.of("jobId",J,"platform","TIKTOK","claimedViews",1234L,
                    "recordingKey","stats-recordings/proof.mp4"));
        } finally {
            server.stop(0);
        }
    }

    @Test void remindersAreGroupedAndDoNotGoToAnotherUser() {
        var reminders = new BrandReminders(db,client,profiles);
        db.update("update users set role='CREATOR' where id=?",UID);
        due(12);
        due(13);
        reminders.remind();
        assertThat(db.queryForObject("select sum(reminder_attempts) from brand_task",Integer.class)).isZero();
        when(client.enabled()).thenReturn(true);
        try {
            db.update("insert into users values(?,'CREATOR')",UID+1);
            db.update("insert into studio_profile values(?,?)",UID+1,56L);
            db.update("update brand_task set creator_id=? where id=?",UID+1,due(14));
            when(profiles.findByTelegramId(56L)).thenReturn(Optional.of(StudioProfile.builder().userId(UID).build()));
            reminders.remind();
            verify(client).sendMessage(eq(CHAT),contains("брони"),any(),isNull());
            verify(client,never()).sendMessage(eq(56L),anyString(),any(),any());
            assertThat(markup.path("inline_keyboard")).hasSize(2);
        } finally {
            db.update("delete from studio_profile where user_id=?",UID+1);
            db.update("delete from users where id=?",UID+1);
        }
    }

    @Test void buttonCodecPaginationAndRussianValues() {
        String callback = data("profiles",C,CH,315);
        assertThat(callback).hasSizeLessThanOrEqualTo(64);
        assertThat(Action.parse(callback).args()).containsExactly(C,CH,"315");
        assertThat(shortText("А🟢В",2)).isEqualTo("А…");
        var chat = new BrandChat(owner,client,CHAT,null,json,service,null);
        var list = Collections.<JsonNode>nCopies(13,json.createObjectNode());
        assertThat(chat.page(list,1,n -> btn("Страница " + n,"menu",n))).hasSize(6);
        assertThat(chat.rows.getFirst()).hasSize(2);
        assertThat(chat.page(list,999,n -> btn("Страница " + n,"menu",n))).hasSize(1);
        assertThatThrownBy(() -> BrandFiles.media(json.createObjectNode(),false)).isInstanceOf(IllegalArgumentException.class);
    }

    private Map<String,Object> publication(boolean verified) {
        return Map.of("platform","TIKTOK","url",URL,"views",5000L,"verified",verified,
                "publishedAt",Instant.now().minusSeconds(10).toString(),
                "opensAt",Instant.now().minusSeconds(5).toString(),"deadline",Instant.now().plusSeconds(3600).toString());
    }

    @Test void mainStudioEntryUsesExistingOfferAccountAndPrivateChat() {
        var users = mock(ru.trafficmarkering.repository.UserRepository.class);
        when(users.findById(UID)).thenReturn(Optional.of(owner));
        var entry = new ru.trafficmarkering.service.studio.telegram.StudioBot(client,null,null,null,profiles,null,null,users,
                new StudioProperties(),"https://example.test",mock(ru.trafficmarkering.service.studio.telegram.TelegramAuthBot.class),null,bot);
        try {
            var message = Map.of("from",Map.of("id",CHAT),"chat",Map.of("id",CHAT,"type","private"),
                    "message_id",1,"text","/start brands");
            ReflectionTestUtils.invokeMethod(entry,"handle",json.valueToTree(Map.of("message",message)));
            verify(service).campaigns(UID);
            String data = markup.at("/inline_keyboard/0/0/callback_data").asText();
            ReflectionTestUtils.invokeMethod(entry,"handle",json.valueToTree(Map.of("callback_query",callback(data,CHAT))));
            verify(service).view(UID,campaign());
            assertThat(html).contains("Профили и контент","1 из 3");
            var group = new HashMap<>(message);
            group.put("chat",Map.of("id",-100,"type","group"));
            ReflectionTestUtils.invokeMethod(entry,"handle",json.valueToTree(Map.of("message",group)));
            verify(service,times(1)).campaigns(UID);
            verify(users,never()).save(any());
        } finally {
            entry.stop();
        }
    }

    @Test void noContentAndGlobalLimitKeepJobsAccessible() {
        character.put("available",0);
        start();
        select("Мой оффер");
        select("Кира");
        assertThat(html).contains("Доступных роликов пока нет");
        assertThat(markup.toString()).doesNotContain("Выбрать ролик").contains("Привязать аккаунт","Мои задания");
        character.put("available",3);
        view.put("pending",3);
        select("‹ Профили");
        select("Кира");
        assertThat(html).contains("3 из 3");
        assertThat(markup.toString()).doesNotContain("Выбрать ролик");
        select("Мои задания");
        select("Нужна ссылка");
        assertThat(markup.toString()).contains("Я опубликовал");
        verify(service,never()).action(any(),any(),eq("reserve"),anyMap());
    }

    @Test void unverifiedPostsOfferEarlyMeasurementAndKeepReserve() {
        job.put("instructions","Снимок исходных правил");
        job.put("links",List.of(publication(false)));
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Сверяем публикацию");
        assertThat(html).contains("Сверяем пост с исходником","место и резерв сохранены","Снимок исходных правил")
                .doesNotContain("Правила &amp; условия");
        assertThat(markup.toString()).contains("Выбрать для оплаты").doesNotContain("Я опубликовал · TikTok");
        assertThat(html).contains("первичный архив","ID публикации","до секунды","за прошлую дату не подходит",
                "ручной проверке","без автоматического отказа или начисления");
        verify(service,never()).action(any(),any(),eq("quote"),anyMap());
        job.put("links",List.of(publication(true)));
        job.put("status","PUBLISHED");
        select("Обновить");
        select("Выбрать для оплаты");
        JsonNode confirmation = markup;
        select("‹ К заданию");
        markup=confirmation;
        select("Зафиксировать и подать");
        verify(service,never()).action(any(),any(),eq("pay"),anyMap());
    }

    @Test void unavailableSnapshotCanBeConfirmedAcrossDeadlineAndNeverChangesPlatform() {
        job.put("status","PUBLISHED");
        Map<String,Object> quote = Map.of("quoteId",Q,"unavailable",true,"capturedAt",Instant.now().minusSeconds(60).toString(),
                "expiresAt",Instant.now().plusSeconds(240).toString());
        var link = new HashMap<>(publication(true));
        link.put("deadline",Instant.now().minusSeconds(2).toString());
        link.put("quote",quote);
        job.put("links",List.of(link));
        when(service.action(UID,campaign(),"quote",Map.of("jobId",J,"platform","TIKTOK"))).thenReturn(quote);
        when(service.action(UID,campaign(),"pay",Map.of("jobId",J,"platform","TIKTOK","quoteId",Q))).thenAnswer(inv -> {
            job.put("status","REVIEW");
            job.put("selectedPlatform","TIKTOK");
            job.put("capturedAt",quote.get("capturedAt"));
            return view;
        });
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Выбрать ссылку");
        select("Выбрать для оплаты");
        assertThat(html).contains("Источник недоступен","время запроса").doesNotContain("5000");
        var confirmation = markup;
        select("Подтвердить и приложить");
        assertThat(html).contains("Время фиксации","Выбрано: TikTok","запись экрана");
        markup=confirmation;
        select("Подтвердить и приложить");
        verify(service,times(1)).action(eq(UID),eq(campaign()),eq("pay"),anyMap());
        assertThat(markup.toString()).doesNotContain("Выбрать для оплаты");
    }

    @Test void staleBudgetButtonCannotConfirmDifferentAmountOrRole() {
        customer();
        select("Мой оффер");
        select("Бюджет");
        text("25");
        var stale = markup;
        text("37");
        var current = markup;
        markup=stale;
        select("Подтвердить бюджет");
        assertThat(html).contains("устарела");
        markup=current;
        owner.setRole(Role.CREATOR);
        select("Подтвердить бюджет");
        verify(campaigns,never()).update(any(),any());
        owner.setRole(Role.FINANCE_MANAGER);
        assertThat(bot.message(owner,CHAT,"/brands","",json.createObjectNode())).isTrue();
        assertThat(html).contains("нужна учётная запись");
    }

    @Test void libraryUsesCharacterEvenWhenAll100RecentVideosAreElsewhere() {
        customer();
        view.put("videos",Collections.nCopies(100,Map.of("id",uuid(),"characterId",uuid(),"title","Чужой")));
        var library = new ArrayList<Map<String,Object>>(Collections.nCopies(6,video));
        library.add(Map.of("id",V,"title","История","enabled",true,"previewStatus","FAILED","characterId",CH));
        when(service.action(UID,campaign(),"library",Map.of("characterId",CH,"offset",0)))
                .thenReturn(Map.of("videos",library,"hasMore",false));
        when(service.action(UID,campaign(),"library",Map.of("characterId",CH,"offset",6)))
                .thenReturn(Map.of("videos",library.subList(6,7),"hasMore",false));
        select("Мой оффер");
        select("Кира");
        select("Страница 2");
        assertThat(html).contains("7. История","превью недоступно").doesNotContain("Чужой");
        select("Повторить превью 7");
        verify(service).action(UID,campaign(),"retryPreview",Map.of("videoId",V));
        select("Снять с выдачи 7");
        verify(service).action(UID,campaign(),"toggle",Map.of("videoId",V,"enabled",false));
    }

    private BrandBatchQueue.Draft stage(UUID id,List<BrandFiles.Media> media) {
        return queue.stage(UID,CHAT,id,campaign(),UUID.fromString(CH),123456,null,media);
    }

    private void restartBot() {
        bot=new BrandBot(client,json,service,new BrandCreator(integration,verification,socialAccounts,files),
                new BrandAdvertiser(files,campaigns,topics));
        start();
    }

    @Test void draftSurvivesRestartWithOriginalRequestAndRequiresNewConsent() throws Exception {
        customer();
        select("Мой оффер");
        select("Загрузить контент");
        select("Кира");
        input(Map.of("video",Map.of("file_id","ref1","file_size",999999999),"caption","Реклама · ИИ"));
        var initial=queue.drafts(UID,CHAT,0).getFirst();
        assertThat(initial.expiresAt()).isBeforeOrEqualTo(Instant.now().plusSeconds(1801));
        select("Проверить список");
        var old=markup;
        restartBot();
        select("Мои загрузки");
        assertThat(html).contains("Черновики","30 минут").doesNotContain("ref1");
        select("Восстановить");
        assertThat(html).contains("Кира &lt;3","Реклама · ИИ","Проверьте партию","Черновик до");
        var current=queue.restore(UID,CHAT,initial.id());
        assertThat(current.expiresAt()).isEqualTo(initial.expiresAt());
        assertThat(current.batchId()).isNotEqualTo(initial.batchId());
        markup=old;
        select("Подтверждаю права");
        assertThat(html).contains("Проверьте партию");
        assertThat(queue.ready()).isEmpty();
        verify(client,never()).download(anyString(),any(),anyLong());
        verify(service,never()).action(any(),any(),eq("upload"),anyMap());
        select("Подтверждаю права");
        assertThat(queue.drafts(UID,CHAT,0)).isEmpty();
        assertThat(queue.history(UID,CHAT,0)).extracting(BrandBatchQueue.Batch::id).containsExactly(initial.id());
        assertThat(queue.submit(UID,CHAT,current,"Повтор",PLATFORMS)).isFalse();
        files.close();
        var pool = (java.util.concurrent.ExecutorService)ReflectionTestUtils.getField(files,"uploads");
        assertThat(pool.awaitTermination(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    @Test void draftBeforeReviewRestoresThenCancelsWithoutEnqueuing() throws Exception {
        customer();
        select("Мой оффер");
        select("Загрузить контент");
        select("Кира");
        input(Map.of("video",Map.of("file_id","refA"),"caption","Первый"));
        restartBot();
        select("Мои загрузки");
        select("Восстановить");
        input(Map.of("video",Map.of("file_id","refB"),"caption","Второй"));
        select("Обновить список");
        assertThat(html).contains("Первый","Второй");
        var before=queue.drafts(UID,CHAT,0).getFirst();
        select("Отменить партию");
        assertThat(queue.drafts(UID,CHAT,0)).isEmpty();
        assertThat(queue.submit(UID,CHAT,before,"Повтор",PLATFORMS)).isFalse();
        assertThat(queue.history(UID,CHAT,0)).isEmpty();
        verify(client,never()).download(anyString(),any(),anyLong());
    }

    @Test void expiredOrForeignDraftCannotBeReadOrTurnedIntoAJob() {
        var d=stage(UUID.randomUUID(),List.of(new BrandFiles.Media(7,"ref","Реклама · ИИ","video/mp4",10)));
        assertThat(queue.drafts(UID,CHAT+1,0)).isEmpty();
        assertThatThrownBy(() -> queue.restore(UID+1,CHAT,d.id())).isInstanceOf(IllegalArgumentException.class);
        assertThat(queue.submit(UID,CHAT+1,d,"Повтор",PLATFORMS)).isFalse();
        db.update("update users set role='CREATOR' where id=?",UID);
        assertThat(queue.drafts(UID,CHAT,0)).isEmpty();
        assertThat(queue.submit(UID,CHAT,d,"Повтор",PLATFORMS)).isFalse();
        db.update("update users set role='CUSTOMER' where id=?",UID);
        try {
            db.update("update campaign set customer_id=? where id=?",UID+1,campaign());
            assertThatThrownBy(() -> queue.restore(UID,CHAT,d.id())).isInstanceOf(IllegalArgumentException.class);
            assertThat(queue.submit(UID,CHAT,d,"Повтор",PLATFORMS)).isFalse();
        } finally {
            db.update("update campaign set customer_id=? where id=?",UID,campaign());
        }
        db.update("update brand_bot_draft set expires_at=now() where id=?",d.id());
        assertThatThrownBy(() -> queue.restore(UID,CHAT,d.id())).isInstanceOf(IllegalArgumentException.class);
        assertThat(queue.submit(UID,CHAT,d,"Повтор",PLATFORMS)).isFalse();
        queue.purgeExpired();
        assertThat(db.queryForObject("select count(*) from brand_bot_draft",Integer.class)).isZero();
        assertThat(queue.ready()).isEmpty();
    }

    @Test void confirmedQueueSurvivesRestartRejectsRacingClaimsAndRetriesSingleUncertainRegistration() {
        customer();
        UUID bid = UUID.randomUUID();
        var media = List.of(new BrandFiles.Media(61,"first","Первый","video/mp4",4),
                new BrandFiles.Media(62,"again","Второй","video/mp4",4));
        var draft = stage(bid,media);
        assertThat(queue.submit(UID,CHAT,draft,"ИИ · реклама",PLATFORMS)).isTrue();
        assertThat(queue.submit(UID,CHAT,draft,"ИИ · реклама",PLATFORMS)).isFalse();
        assertThat(queue.history(UID,CHAT,0)).hasSize(1);
        assertThat(queue.history(UID,CHAT+1,0)).isEmpty();
        assertThatThrownBy(() -> queue.find(UID+1,CHAT,bid)).isInstanceOf(IllegalArgumentException.class);
        var original=queue.claim(bid).orElseThrow();
        assertThat(queue.claim(bid)).isEmpty();
        original.items().set(0,new BrandBatchQueue.Item(media.get(0),BrandBatchQueue.State.OK,"first-key",PLATFORMS));
        original.items().set(1,new BrandBatchQueue.Item(media.get(1),BrandBatchQueue.State.UPLOADED,"same-key",PLATFORMS));
        assertThat(queue.save(original,false)).isTrue();
        db.update("update brand_bot_batch set lease_until=now()-interval '1 second' where id=?",bid);
        var restarted=new BrandBatchQueue(db,json);
        assertThat(restarted.ready()).containsExactly(bid);
        var active=restarted.claim(bid).orElseThrow();
        assertThat(queue.save(original,true)).isFalse();
        assertThat(active.items().getLast().key()).isEqualTo("same-key");
        active.items().set(1,active.items().getLast().with(BrandBatchQueue.State.FAILED));
        assertThat(restarted.save(active,true)).isTrue();
        select("Мои загрузки");
        select("Есть ошибки");
        assertThat(html).contains("Загружено: 1","Второй");
        var old = markup;
        select("Повторить ошибки");
        verify(client,timeout(5000)).sendMessage(eq(CHAT),contains("Загружено: 2"),any(),isNull());
        markup=old;
        select("Повторить ошибки");
        assertThat(html).contains("Загружено: 2","ошибки: 0");
        verify(service,times(1)).action(UID,campaign(),"video",Map.of("key","same-key","characterId",CH,"title","Второй","allowedPlatforms",PLATFORMS));
        verify(service,never()).action(any(),any(),eq("upload"),anyMap());
        verify(client,never()).download(anyString(),any(),anyLong());
        db.update("update brand_bot_batch set created_at=now()-interval '25 hours' where id=?",bid);
        queue.purgeExpired();
        assertThat(db.queryForObject("select count(*) from brand_bot_batch",Integer.class)).isZero();
    }

    private UUID due(int hours) {
        UUID id=UUID.randomUUID();
        db.update("""
                insert into brand_task(id,campaign_id,creator_id,status,created_at,expires_at)
                values(?,?,?,'RESERVED',now()-?*interval '1 hour',now()+(24-?)*interval '1 hour')
                """,id,campaign(),UID,hours,hours);
        return id;
    }

    // Run a second committed transaction after the claim, before Telegram is invoked.
    private BrandReminders beforeReminder(Runnable afterClaim) {
        db.update("update users set role='CREATOR' where id=?",UID);
        when(client.enabled()).thenReturn(true);
        doAnswer(i->{
            assertThat(db.queryForObject("select count(*) from brand_task where reminded_at is not null",Integer.class))
                    .isPositive();
            afterClaim.run();
            return Optional.of(StudioProfile.builder().userId(UID).telegramId(CHAT).build());
        }).when(profiles).findByTelegramId(CHAT);
        return new BrandReminders(db,client,profiles);
    }

    @Test void reminderDropsPublishedButtonAfterClaimAndKeepsOnlyOtherJob() {
        UUID posted=due(12),open=due(14);
        var reminders=beforeReminder(()->{
            db.update("insert into brand_post values(?)",posted);
            db.update("update brand_task set status='PUBLISHED' where id=?",posted);
        });
        reminders.remind();
        verify(client,times(1)).sendMessage(eq(CHAT),anyString(),any(),isNull());
        assertThat(markup.path("inline_keyboard")).hasSize(1);
        assertThat(markup.at("/inline_keyboard/0/0/callback_data").asText()).isEqualTo(data("job",C,open));
    }

    @Test void reminderDropsEntireGroupWhenBothPostsArriveEvenBeforeReview() {
        UUID first=due(13),second=due(12);
        beforeReminder(()->{
            db.update("insert into brand_post values(?),(?)",first,second);
            db.update("update brand_task set status='PUBLISHED' where id=?",first);
        }).remind();
        verify(client,never()).sendMessage(anyLong(),anyString(),any(),any());
    }

    @Test void reminderRechecksRoleAndChatEvenIfRepositoryReadWasStale() {
        due(14);
        beforeReminder(()->db.update("update users set role='CUSTOMER' where id=?",UID)).remind();
        db.update("update brand_task set reminded_at=null");
        try {
            beforeReminder(()->db.update("update studio_profile set telegram_id=? where user_id=?",CHAT+1,UID)).remind();
            verify(client,never()).sendMessage(anyLong(),anyString(),any(),any());
        } finally {
            db.update("update studio_profile set telegram_id=? where user_id=?",CHAT,UID);
        }
    }

    @Test void reminderRejectsChangedClaimExpiredOrCancelledTask() {
        var newer=due(14);
        var expired=due(13);
        var cancelled=due(12);
        beforeReminder(()->{
            db.update("update brand_task set reminded_at=reminded_at+interval '1 second' where id=?",newer);
            db.update("update brand_task set expires_at=now() where id=?",expired);
            db.update("update brand_task set status='INSPECTION' where id=?",cancelled);
        }).remind();
        verify(client,never()).sendMessage(anyLong(),anyString(),any(),any());
    }

    @Test void reminderUsesTelegramRetryAfterWithoutRepeatingStaleWork() throws Exception {
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                calls.incrementAndGet();
                byte[] reply="""
                        {"ok":false,"error_code":429,"description":"test","parameters":{"retry_after":1200}}
                        """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429,reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        try {
            var config=new StudioProperties.Telegram();
            config.setApiUrl("http://127.0.0.1:"+server.getAddress().getPort()+"/");
            config.setBotToken("fixture");
            var fake=new TelegramClient(config,json);
            db.update("update users set role='CREATOR' where id=?",UID);
            UUID job=due(12);
            Timestamp before=db.queryForObject("select clock_timestamp()",Timestamp.class);
            new BrandReminders(db,fake,profiles).remind();
            assertThat(calls.get()).isOne();
            var next=db.queryForObject("select reminder_next_at from brand_task where id=?",Timestamp.class,job);
            assertThat(next.toInstant()).isAfterOrEqualTo(before.toInstant().plusSeconds(1200));
            db.update("update brand_task set reminder_next_at=reminder_next_at-interval '6 minutes'");
            new BrandReminders(db,fake,profiles).remind();
            assertThat(calls.get()).isOne();
            db.update("update brand_task set reminder_next_at=now()-interval '1 second'");
            db.update("insert into brand_post values(?)",job);
            new BrandReminders(db,fake,profiles).remind();
            assertThat(calls.get()).isOne();
        } finally {
            server.stop(0);
        }
    }

    @Test void sqlReminderGroupsOnceAndRetriesOnlyDefiniteTemporaryRefusal() {
        when(client.enabled()).thenReturn(true);
        var reminders = new BrandReminders(db,client,profiles);
        db.update("update users set role='CREATOR' where id=?",UID);
        UUID first=due(12), second=due(13), late=due(24), early=due(11), checking=due(14);
        db.update("insert into brand_post values(?)",checking);
        doThrow(new TelegramClient.TelegramException(429,"limited"))
                .doThrow(new TelegramClient.TelegramException(503,"unavailable"))
                .doReturn(null).when(client).sendMessage(eq(CHAT),contains("брони"),any(),isNull());
        for (int attempt=1; attempt<=3; attempt++) {
            Instant before=db.queryForObject("select clock_timestamp()",Timestamp.class).toInstant();
            reminders.remind();
            if (attempt<3) {
                var next=db.queryForObject("select reminder_next_at from brand_task where id=?",Timestamp.class,first);
                assertThat(next.toInstant()).isAfterOrEqualTo(before.plusSeconds(300L*attempt));
            }
            reminders.remind();
            verify(client,times(attempt)).sendMessage(eq(CHAT),contains("брони"),
                    argThat(m->m.toString().contains("Задание 2") && !m.toString().contains("Задание 3")),isNull());
            assertThat(db.queryForObject("select reminder_attempts from brand_task where id=?",Integer.class,first)).isEqualTo(attempt);
            db.update("update brand_task set reminder_next_at=now()-interval '10 minutes' where reminder_attempts>0");
        }
        reminders.remind();
        verify(client,times(3)).sendMessage(eq(CHAT),contains("брони"),any(),isNull());
        assertThat(db.queryForList("select id from brand_task where reminded_at is not null",UUID.class))
                .containsExactlyInAnyOrder(first,second);
        assertThat(db.queryForList("select id from brand_task where reminder_attempts=0",UUID.class))
                .containsExactlyInAnyOrder(late,early,checking);
    }

    @Test void reminderRefusalExhaustsThreeAttemptsEvenAcrossRestarts() {
        when(client.enabled()).thenReturn(true);
        db.update("update users set role='CREATOR' where id=?",UID);
        due(13);
        doThrow(new TelegramClient.TelegramException(429,"limited"))
                .when(client).sendMessage(eq(CHAT),anyString(),any(),isNull());
        for (int run=0;run<5;run++) {
            new BrandReminders(db,client,profiles).remind();
            db.update("update brand_task set reminder_next_at=now()-interval '1 second'");
        }
        verify(client,times(3)).sendMessage(eq(CHAT),anyString(),any(),isNull());
        assertThat(db.queryForObject("select reminder_attempts from brand_task where reminded_at is not null",Integer.class))
                .isEqualTo(3);
    }

    @Test void unknownMessageAcknowledgmentDoesNotCauseRepeatedRemindersAfterRestart() {
        when(client.enabled()).thenReturn(true);
        db.update("update users set role='CREATOR' where id=?",UID);
        due(14);
        doThrow(new TelegramClient.TelegramException(0,"unknown ACK"))
                .when(client).sendMessage(eq(CHAT),contains("брони"),any(),isNull());
        new BrandReminders(db,client,profiles).remind();
        new BrandReminders(db,client,profiles).remind();
        verify(client,times(1)).sendMessage(eq(CHAT),contains("брони"),any(),isNull());
    }

    @Test void pendingBatchCanBeReviewedViaBrandsAndDelayedCancelCannotDiscardNewBatch() {
        customer();
        select("Мой оффер");
        select("Загрузить контент");
        select("Кира");
        JsonNode oldCancel=markup;
        input(Map.of("video",Map.of("file_id","f"),"caption","Первый"));
        assertThat(bot.message(owner,CHAT,"/brands","",json.createObjectNode())).isTrue();
        assertThat(html).contains("Проверьте партию","Первый");
        select("Отменить партию");
        select("Загрузить контент");
        input(Map.of("video",Map.of("file_id","s"),"caption","Второй"));
        markup=oldCancel;
        select("Отменить партию");
        assertThat(html).contains("устарела");
        assertThat(bot.message(owner,CHAT,"/brands","",json.createObjectNode())).isTrue();
        assertThat(html).contains("Второй").doesNotContain("Первый");
        verify(client,never()).download(anyString(),any(),anyLong());
    }

    private static void restrictChats(String allowed,Object... targets) {
        var env = new MockEnvironment();
        env.setActiveProfiles("offer-test");
        if (allowed!=null) env.setProperty("offer.delivery.test-chats",allowed);
        var guard = new DeliveryGuard(env);
        assertThat(guard.restricted()).isTrue();
        for (Object target : targets) ReflectionTestUtils.setField(target,"guard",guard);
    }

    @Test void testProfileFiltersReminderBeforeClaimAndLeavesOtherChatUnchanged() {
        var reminders = new BrandReminders(db,client,profiles);
        when(client.enabled()).thenReturn(true);
        db.update("update users set role='CREATOR' where id=?",UID);
        UUID mine=due(13), other=due(14);
        try {
            db.update("insert into users values(?,'CREATOR')",UID+1);
            db.update("insert into studio_profile values(?,?)",UID+1,CHAT+1);
            db.update("update brand_task set creator_id=? where id=?",UID+1,other);
            when(profiles.findByTelegramId(CHAT+1)).thenReturn(Optional.of(
                    StudioProfile.builder().userId(UID+1).telegramId(CHAT+1).build()));
            restrictChats(null,reminders);
            reminders.remind();
            verify(client,never()).sendMessage(anyLong(),anyString(),any(),any());
            assertThat(db.queryForObject("select sum(reminder_attempts) from brand_task",Integer.class)).isZero();
            restrictChats(Long.toString(CHAT),reminders);
            reminders.remind();
            reminders.remind();
            verify(client).sendMessage(eq(CHAT),contains("брони"),any(),isNull());
            verify(client,never()).sendMessage(eq(CHAT+1),anyString(),any(),any());
            assertThat(db.queryForList("select id from brand_task where reminded_at is not null",UUID.class))
                    .containsExactly(mine);
            assertThat(db.queryForObject("select reminder_attempts from brand_task where id=?",Integer.class,other))
                    .isZero();
        } finally {
            db.update("delete from studio_profile where user_id=?",UID+1);
            db.update("delete from users where id=?",UID+1);
        }
    }

    @Test void testProfileSkipsOlderBlockedBatchesBeforeLimitAndDirectClaim() throws Exception {
        var id=UUID.randomUUID();
        var m=new BrandFiles.Media(11,"fake","Реклама · ИИ","video/mp4",999999999);
        assertThat(queue.submit(UID,CHAT,stage(id,List.of(m)),"Реклама · ИИ",PLATFORMS)).isTrue();
        // Simulate older saved jobs, ahead of the permitted one in the four-row sweep.
        var other=UUID.randomUUID();
        for (int i=0;i<4;i++) db.update("""
                insert into brand_bot_batch(id,user_id,chat_id,campaign_id,character_id,destination,files,created_at)
                select ?,user_id,?,campaign_id,character_id,destination,files,now()-interval '1 hour'
                from brand_bot_batch where id=?
                """,i==0?other:UUID.randomUUID(),CHAT+1,id);
        when(client.enabled()).thenReturn(true);
        restrictChats("",files,queue);
        files.recover();
        assertThat(queue.ready()).isEmpty();
        assertThat(queue.claim(id)).isEmpty();
        assertThat(queue.claim(other)).isEmpty();
        assertThat(db.queryForObject("select count(*) from brand_bot_batch where lease_id is not null",Integer.class))
                .isZero();
        restrictChats(Long.toString(CHAT),files,queue);
        assertThat(queue.ready()).containsExactly(id);
        assertThat(queue.claim(other)).isEmpty();
        files.recover();
        files.close();
        var pool=(java.util.concurrent.ExecutorService)ReflectionTestUtils.getField(files,"uploads");
        assertThat(pool.awaitTermination(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(db.queryForObject("""
                select count(*) from brand_bot_batch where chat_id=? and lease_id is null
                and finished_at is null and revision=0
                """,Integer.class,CHAT+1)).isEqualTo(4);
        assertThat(queue.find(UID,CHAT,id).finished()).isTrue();
        verify(client).sendMessage(eq(CHAT),contains("ошибки: 1"),any(),isNull());
        verify(client,never()).sendMessage(eq(CHAT+1),anyString(),any(),any());
        verify(client,never()).download(anyString(),any(),anyLong());
    }

    @Test void testProfileDirectScheduleWaitsForVerifiedTransport() throws Exception {
        var id=UUID.randomUUID();
        var m=new BrandFiles.Media(12,"fake","Реклама · ИИ","video/mp4",999999999);
        assertThat(queue.submit(UID,CHAT,stage(id,List.of(m)),"Реклама · ИИ",PLATFORMS)).isTrue();
        restrictChats(Long.toString(CHAT),files,queue);
        when(client.enabled()).thenReturn(false);
        files.recover();
        ReflectionTestUtils.invokeMethod(files,"schedule",id);
        files.close();
        var pool=(java.util.concurrent.ExecutorService)ReflectionTestUtils.getField(files,"uploads");
        assertThat(pool.awaitTermination(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(queue.ready()).containsExactly(id);
        assertThat(queue.find(UID,CHAT,id).lease()).isNull();
        verify(client,never()).sendMessage(anyLong(),anyString(),any(),any());
        verify(client,never()).download(anyString(),any(),anyLong());
    }

    @Test void restartSkipsRevokedTelegramLinkWithoutSendingOrRegisteringFiles() throws Exception {
        UUID id=UUID.randomUUID();
        assertThat(queue.submit(UID,CHAT,stage(id,List.of(new BrandFiles.Media(10,"x","Тест","video/mp4",10))),
                "Реклама · синтетический профиль",PLATFORMS)).isTrue();
        when(profiles.findByTelegramId(CHAT)).thenReturn(Optional.of(StudioProfile.builder().userId(UID+1).telegramId(CHAT).build()));
        when(client.enabled()).thenReturn(true);
        files.recover();
        files.close();
        var pool = (java.util.concurrent.ExecutorService)ReflectionTestUtils.getField(files,"uploads");
        assertThat(pool.awaitTermination(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(queue.find(UID,CHAT,id).retryable()).isTrue();
        verify(service,never()).action(any(),any(),anyString(),anyMap());
        verify(client,never()).download(anyString(),any(),anyLong());
        verify(client,never()).sendMessage(anyLong(),anyString(),any(),any());
    }

    @Test void noInventedViewsOrRepeatedPreviewWhenRetryExhausted() {
        customer();
        view.put("videos",List.of(Map.of("id",V,"title","История","enabled",true,"previewStatus","FAILED",
                "canRetryPreview",false,"characterId",CH)));
        view.put("stats",List.of(Map.of("characterId",CH,"posts",1,"spent",0,"creators",1,
                "leaders",List.of(Map.of("name","Тест")))));
        select("Мой оффер");
        select("Кира");
        assertThat(markup.toString()).doesNotContain("Повторить превью");
        select("‹ Оффер");
        select("Статистика");
        assertThat(html).contains("Среднее —","просмотров нет данных","Тест · нет данных");
        assertThat(html).doesNotContain("0 просмотров","Расход за 1 000");
    }

    @Test void publishedTaskAllowsOnlyRetainedSlotsAfterExpiryAndShowsModerationReason() {
        job.put("status","PUBLISHED");
        job.put("expiresAt",Instant.now().minusSeconds(10).toString());
        job.put("platforms",List.of("TIKTOK","INSTAGRAM"));
        var link = new HashMap<>(publication(true));
        link.put("publishedAt",Instant.now().minusSeconds(120).toString());
        job.put("links",List.of(link));
        job.put("reviewReason","Проверьте <исходник> & подпись");
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Выбрать ссылку");
        assertThat(html).contains("Проверьте &lt;исходник&gt; &amp; подпись","в течение 24 часов брони");
        assertThat(markup.toString()).contains("Я опубликовал · Reels")
                .doesNotContain("Я опубликовал · TikTok","Я опубликовал · Shorts","Скачать исходник");
        select("Я опубликовал · Reels");
        text(URL);
        verify(service).action(UID,campaign(),"publish",Map.of("platform","INSTAGRAM","url",URL,"jobId",J));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"RESERVED","INSPECTION","PUBLISHED"})
    void earlyQuoteLocksSelectionUntilSourceMatch(String status) {
        job.put("status",status);
        job.put("links",List.of(publication(false)));
        boolean outage="INSPECTION".equals(status);
        if (outage) when(service.action(UID,campaign(),"quote",Map.of("jobId",J,"platform","TIKTOK")))
                .thenReturn(Map.of("quoteId",Q,"capturedAt",Instant.now().toString(),"unavailable",true));
        when(service.action(UID,campaign(),"pay",Map.of("jobId",J,"platform","TIKTOK","quoteId",Q))).thenAnswer(inv->{
            job.put("awaitingMatch",true);
            job.put("capturedAt",Instant.now().toString());
            job.put("selectedPlatform","TIKTOK");
            job.put("views",outage ? null : 5000L);
            return view;
        });
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Пляж");
        var old=markup;
        select("Выбрать для оплаты");
        var confirm=markup;
        select("Подтвердить замер");
        markup=confirm;
        select("Подтвердить замер");
        markup=old;
        select("Я опубликовал · Reels");
        assertThat(html).contains("Замер сохранён. Ждём сверки с исходником, начисления нет","Время фиксации","Выбрано: TikTok");
        assertThat(markup.toString()).doesNotContain("Выбрать для оплаты","Я опубликовал","Приложить запись экрана");
        verify(service,times(1)).action(eq(UID),eq(campaign()),eq("pay"),anyMap());
        verify(service,never()).action(eq(UID),eq(campaign()),eq("publish"),anyMap());
        job.put("awaitingMatch",false);
        job.put("links",List.of(publication(true)));
        job.put("status",outage ? "REVIEW" : "SUBMITTED");
        select("Обновить");
        assertThat(html).contains(outage ? "запись экрана" : "На модерации");
    }

    private void revisedAfterMatch() {
        job.put("status","PUBLISHED");
        job.put("selectedPlatform","INSTAGRAM");
        job.put("awaitingMatch",false);
        job.put("views",5000L);
        job.put("capturedAt","2025-01-03T08:12:00Z");
        job.put("expiresAt","2025-01-02T10:00:00Z");
        job.put("links",List.of(Map.of("platform","INSTAGRAM","url",URL,"verified",true,
                "publishedAt","2025-01-01T11:00:00Z","opensAt","2025-01-02T11:00:00Z",
                "deadline","2025-01-08T11:00:00Z"),publication(true)));
        job.put("revised",Map.of("amount",1375L,"quoteId",Q));
    }

    @Test void afterMatchOnlyReconfirmSavedMeasurementEvenBeyondSevenDays() {
        job.put("status","PUBLISHED");
        job.put("links",List.of(publication(true)));
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Выбрать ссылку");
        var oldLinks=markup;
        select("Выбрать для оплаты");
        var oldPay=markup;
        clearInvocations(service);
        revisedAfterMatch();
        select("Зафиксировать и подать");
        markup=oldLinks;
        select("Я опубликовал · Reels");
        markup=oldLinks;
        select("Выбрать для оплаты");
        markup=oldPay;
        select("Зафиксировать и подать");
        select("Мои задания");
        select("Подтвердите сумму");
        assertThat(html).contains("Выбрано: Reels","5000 просмотров","03.01 11:12 МСК","лимит просмотров",
                "уже поданы в срок","$13.75").doesNotContain("Подача с","Без подачи оплаты не будет","Прикрепите все размещения");
        assertThat(markup.toString()).contains("Подтвердить новую сумму","Открыть публикацию · Reels")
                .doesNotContain("Я опубликовал","Выбрать для оплаты","Приложить запись","Открыть публикацию · TikTok");
        verify(service,never()).action(any(),any(),anyString(),anyMap());
        var request=Map.<String,Object>of("jobId",J,"platform","INSTAGRAM","quoteId",Q);
        when(service.action(UID,campaign(),"reconfirm",request)).thenAnswer(inv->{
            job.remove("revised");
            job.put("status","SUBMITTED");
            return view;
        });
        var button=markup;
        select("Подтвердить новую сумму");
        assertThat(html).contains("На модерации","5000 просмотров");
        assertThat(markup.toString()).doesNotContain("Подтвердить новую сумму");
        markup=button;
        select("Подтвердить новую сумму");
        verify(service).action(UID,campaign(),"reconfirm",request);
        verify(service,times(1)).action(any(),any(),anyString(),anyMap());
    }

    @Test void staleRevisionRestartAndRepricingRaceRequireNewExplicitConsent() {
        revisedAfterMatch();
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Подтвердите сумму");
        var stale=markup;
        job.put("revised",Map.of("amount",1425L,"quoteId",Q));
        select("Подтвердить новую сумму");
        assertThat(html).contains("$14.25");
        String next=uuid();
        job.put("revised",Map.of("amount",1425L,"quoteId",next));
        select("Подтвердить новую сумму");
        restartBot();
        markup=stale;
        select("Подтвердить новую сумму");
        verify(service,never()).action(any(),any(),anyString(),anyMap());
        var request=Map.<String,Object>of("jobId",J,"platform","INSTAGRAM","quoteId",next);
        when(service.action(UID,campaign(),"reconfirm",request)).thenAnswer(inv->{
            job.put("revised",Map.of("amount",1250L,"quoteId",uuid()));
            throw new IllegalArgumentException("Сумма изменилась");
        });
        clearInvocations(service);
        var previous=markup;
        select("Подтвердить новую сумму");
        verify(service,times(2)).view(UID,campaign());
        assertThat(html).contains("$12.50","03.01 11:12 МСК").doesNotContain("$14.25");
        assertThat(markup.toString()).contains("Подтвердить новую сумму");
        markup=previous;
        select("Подтвердить новую сумму");
        verify(service).action(UID,campaign(),"reconfirm",request);
        verify(service,times(1)).action(any(),any(),anyString(),anyMap());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"BLOCKED","BELOW_MIN"})
    void eligibilityHoldDisablesProofAndReconfirmationUntilRelease(String hold) throws Exception {
        revisedAfterMatch();
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Подтвердите сумму");
        var revisedButton=markup;
        job.put("status","REVIEW");
        job.remove("revised");
        select("Обновить");
        var proofButton=markup;
        select("Приложить запись экрана");
        job.put("eligibilityHold",hold);
        job.put("reviewReason","Решение <ожидается>");
        input(Map.of("video",Map.of("file_id","late"),"caption","1234"));
        markup=proofButton;
        select("Приложить запись экрана");
        markup=revisedButton;
        select("Подтвердить новую сумму");
        assertThat(html).contains("BLOCKED".equals(hold) ? "Антифрод" : "меньше минимума",
                "Решение &lt;ожидается&gt;","Ждём решения","резерв сохранены","начисления нет",
                "Reels","5000 просмотров","03.01.2025 11:12:00 МСК")
                .doesNotContain("запись экрана","Подача с","Предварительно","источник не ответит");
        assertThat(markup.toString()).doesNotContain("Приложить","Подтвердить новую сумму","Выбрать для оплаты","Я опубликовал");
        verify(client,never()).download(anyString(),any(),anyLong());
        verify(service,never()).action(any(),any(),anyString(),anyMap());
        job.remove("eligibilityHold");
        revisedAfterMatch();
        select("Обновить");
        assertThat(markup.toString()).contains("Подтвердить новую сумму").doesNotContain("Приложить запись");
    }

    @Test void reconnectPreservesSelectedAccountRequiresFreshConsentAndWaitsForAdmin() throws Exception {
        revisedAfterMatch();
        job.remove("revised");
        job.put("status","REVIEW");
        job.put("eligibilityHold","OWNERSHIP");
        job.put("reconnectRequired",true);
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Нужно восстановить связь");
        assertThat(html).contains("Reels","той же учётной записи Offer","активный аккаунт с тем же ID",
                "администратор отдельно","начисления нет");
        assertThat(markup.toString()).contains("Восстановить связь","Открыть Offer на сайте")
                .doesNotContain("Приложить запись","Подтвердить новую сумму","Выбрать для оплаты","Я опубликовал");
        var first=markup;
        job.put("selectedPlatform","TIKTOK");
        select("Восстановить связь");
        assertThat(html).contains("TikTok");
        verify(service,never()).action(any(),any(),anyString(),anyMap());
        job.put("selectedPlatform","INSTAGRAM");
        select("Обновить");
        var request=Map.<String,Object>of("jobId",J,"platform","INSTAGRAM");
        when(service.action(UID,campaign(),"reconnect",request))
                .thenThrow(new IllegalArgumentException("Проверьте <ID> аккаунта")).thenAnswer(inv->{
                    job.put("reconnectRequired",false);
                    return view;
                });
        select("Восстановить связь");
        assertThat(html).contains("Проверьте &lt;ID&gt; аккаунта");
        select("Восстановить связь");
        assertThat(html).contains("Связь с исходным аккаунтом восстановлена","администратор отдельно","начисления нет");
        assertThat(markup.toString()).doesNotContain("Восстановить связь","Приложить","Подтвердить","Выбрать для оплаты");
        markup=first;
        select("Восстановить связь");
        verify(service,times(2)).action(UID,campaign(),"reconnect",request);
        verify(service,times(2)).action(any(),any(),anyString(),anyMap());
        verify(client,never()).download(anyString(),any(),anyLong());
        job.remove("eligibilityHold");
        revisedAfterMatch();
        select("Обновить");
        assertThat(markup.toString()).contains("Подтвердить новую сумму");
    }

    @Test void repeatedProofUsesOnlySavedClaimAndExplainsFileBoundaries() throws Exception {
        job.put("status","REVIEW");
        job.put("selectedPlatform","TIKTOK");
        job.put("claimedViews",1234L);
        job.put("proofIssue","Нужны секунды");
        start();
        select("Мой оффер");
        select("Мои задания");
        select("На проверке");
        assertThat(html).contains("1234","Нужны секунды","20 МБ (20 000 000 байт)","200 МиБ");
        select("Приложить запись экрана");
        assertThat(html).contains("без подписи","1234","20 МБ (20 000 000 байт)","200 МиБ");
        input(Map.of("video",Map.of("file_id","late"),"caption","1235"));
        assertThat(html).contains("изменить нельзя");
        input(Map.of("video",Map.of("file_id","large","file_size",20_000_001)));
        assertThat(html).contains("слишком большой","20 МБ","200 МиБ");
        verify(client,never()).download(anyString(),any(),anyLong());
        verify(service,never()).action(any(),any(),anyString(),anyMap());
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/put",exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200,-1);
            }
        });
        server.start();
        try {
            var presign=Map.<String,Object>of("jobId",J,"platform","TIKTOK","contentType","video/mp4");
            when(service.action(UID,campaign(),"recording",presign))
                    .thenReturn(Map.of("uploadUrl","http://127.0.0.1:"+server.getAddress().getPort()+"/put","key","same-proof"));
            doAnswer(inv->Files.writeString((Path)inv.getArgument(1),"fake")).when(client).download(eq("exact"),any(),eq(20_000_000L));
            input(Map.of("video",Map.of("file_id","exact","file_size",20_000_000)));
            verify(client).download(eq("exact"),any(),eq(20_000_000L));
            verify(service).action(UID,campaign(),"pay",Map.of("jobId",J,"platform","TIKTOK","claimedViews",1234L,
                    "recordingKey","same-proof"));
        } finally {
            server.stop(0);
        }
    }

    @Test void proofLimitUsesConfiguredServerAndExistingBrandCap() {
        var settings = new StudioProperties();
        settings.getTelegram().setApiUrl("http://127.0.0.1:8081");
        var local = new BrandFiles(settings,storage,client,profiles,queue,service);
        try {
            assertThat(local.proofLimits()).contains("80 МиБ (83 886 080 байт)","200 МиБ");
            settings.setSourceMaxBytes(600L*1024*1024);
            assertThat(local.proofLimits()).contains("500 МиБ (524 288 000 байт)","200 МиБ");
        } finally {
            local.close();
        }
    }

    private void legacyJob() {
        job.put("status","SUBMITTED");
        job.put("legacyProofRequired",true);
        job.put("selectedPlatform","TIKTOK");
        job.put("views",3210L);
        job.put("capturedAt","2025-01-03T08:12:42Z");
        var link=new HashMap<>(publication(true));
        link.put("videoKey","TIKTOK:123456");
        job.put("links",List.of(link));
    }

    @Test void legacyProofReplacesOnlyArchivedEvidenceWithoutCaptionOrNewSubmission() throws Exception {
        legacyJob();
        job.put("proofIssue","Архив <нечитабелен>");
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Нужна исходная запись");
        assertThat(html).contains("TIKTOK:123456","03.01.2025 11:12:42 МСК","3210 просмотров","Архив &lt;нечитабелен&gt;");
        assertThat(markup.toString()).doesNotContain("Выбрать для оплаты","Я опубликовал","Приложить запись экрана");
        var legacyButton=markup;
        select("Приложить исходную запись");
        assertThat(html).contains("20 МБ (20 000 000 байт)","200 МиБ","Число просмотров вводить не нужно","Новая заявка не создаётся","TIKTOK:123456",
                "03.01.2025 11:12:42 МСК").doesNotContain("в подписи");
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var uploads=new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/put",exchange -> {
            try (exchange) {
                if ("PUT".equals(exchange.getRequestMethod())
                        && "video/mp4".equals(exchange.getRequestHeaders().getFirst("Content-Type"))
                        && Arrays.equals(exchange.getRequestBody().readAllBytes(),new byte[]{1,2,3})) uploads.incrementAndGet();
                exchange.sendResponseHeaders(200,-1);
            }
        });
        server.start();
        try {
            var presign=Map.<String,Object>of("jobId",J,"platform","TIKTOK","contentType","video/mp4");
            var replace=Map.<String,Object>of("jobId",J,"platform","TIKTOK","recordingKey","archive-key");
            when(service.action(UID,campaign(),"legacyRecording",presign))
                    .thenReturn(Map.of("uploadUrl","http://127.0.0.1:"+server.getAddress().getPort()+"/put","key","archive-key"));
            when(service.action(UID,campaign(),"replaceRecording",replace)).thenAnswer(inv->{
                job.remove("legacyProofRequired");
                job.remove("proofIssue");
                return view;
            });
            doAnswer(inv->Files.write((Path)inv.getArgument(1),new byte[]{1,2,3})).when(client).download(eq("archive"),any(),anyLong());
            input(Map.of("video",Map.of("file_id","archive")));
            assertThat(uploads.get()).isEqualTo(1);
            assertThat(html).contains("На модерации","3210 просмотров");
            markup=legacyButton;
            select("Приложить исходную запись");
            assertThat(markup.toString()).doesNotContain("Приложить исходную запись");
            verify(service).action(UID,campaign(),"legacyRecording",presign);
            verify(service).action(UID,campaign(),"replaceRecording",replace);
            verify(service,times(2)).action(any(),any(),anyString(),anyMap());
        } finally {
            server.stop(0);
        }
    }

    @Test void staleLegacyPromptCannotReplaceAnotherSnapshotOrBecomeANewPayment() throws Exception {
        legacyJob();
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Нужна исходная запись");
        var old=markup;
        select("Приложить исходную запись");
        job.put("capturedAt","2025-01-03T08:12:43Z");
        input(Map.of("video",Map.of("file_id","stale"),"caption","999999"));
        assertThat(html).contains("11:12:43");
        job.put("status","REVIEW");
        job.remove("legacyProofRequired");
        markup=old;
        select("Приложить исходную запись");
        assertThat(markup.toString()).contains("Приложить запись экрана");
        verify(client,never()).download(anyString(),any(),anyLong());
        verify(service,never()).action(any(),any(),anyString(),anyMap());
    }

    @Test void changedPlatformsRequireFreshConsentAndDoNotExpandOnRetry() {
        customer();
        view.put("platforms",List.of("TIKTOK"));
        select("Мой оффер");
        select("Загрузить контент");
        select("Кира");
        input(Map.of("video",Map.of("file_id","f"),"caption","Реклама · синтетический профиль"));
        select("Проверить список");
        var stale=markup;
        assertThat(html).contains("TikTok").doesNotContain("Shorts");
        view.put("platforms",List.of("TIKTOK","YOUTUBE_SHORTS"));
        select("Подтверждаю права");
        assertThat(html).contains("условия изменились","Shorts");
        markup=stale;
        select("Подтверждаю права");
        assertThat(queue.history(UID,CHAT,0)).isEmpty();
        verify(client,never()).download(anyString(),any(),anyLong());
        view.put("platforms",List.of());
        select("Подтверждаю права");
        assertThat(html).contains("выберите площадки");
        assertThat(queue.history(UID,CHAT,0)).isEmpty();
    }

    @Test void lostPutResponseSurvivesRestartWithOriginalScopeAndNoNewUpload() throws Exception {
        UUID id=UUID.randomUUID();
        var original=List.of("YOUTUBE_SHORTS");
        assertThat(queue.submit(UID,CHAT,stage(id,List.of(new BrandFiles.Media(12,"x","Тест","video/mp4",10))),
                "Реклама · ИИ",original)).isTrue();
        var claimed=queue.claim(id).orElseThrow();
        claimed.items().set(0,claimed.items().getFirst().with(BrandBatchQueue.State.PRESIGNED,"accepted-key"));
        assertThat(queue.save(claimed,false)).isTrue();
        db.update("update brand_bot_batch set lease_until=now()-interval '1 second' where id=?",id);
        view.put("platforms",PLATFORMS);
        when(client.enabled()).thenReturn(true);
        files.recover();
        verify(client,timeout(10000)).sendMessage(eq(CHAT),contains("Загружено: 1"),any(),isNull());
        verify(service).action(UID,campaign(),"video",Map.of("key","accepted-key","title","Тест","characterId",CH,"allowedPlatforms",original));
        verify(client,never()).download(anyString(),any(),anyLong());
        verify(service,never()).action(any(),any(),eq("upload"),anyMap());
        assertThat(queue.find(UID,CHAT,id).items().getFirst().allowedPlatforms()).containsExactly("YOUTUBE_SHORTS");
    }

    @Test void roleRevokedStopsBeforeDownloadOrReport() throws Exception {
        UUID id=UUID.randomUUID();
        assertThat(queue.submit(UID,CHAT,stage(id,List.of(new BrandFiles.Media(10,"x","Тест","video/mp4",10))),
                "Реклама · ИИ",PLATFORMS)).isTrue();
        db.update("update users set role='CREATOR' where id=?",UID);
        when(client.enabled()).thenReturn(true);
        files.recover();
        files.close();
        var pool = (java.util.concurrent.ExecutorService)ReflectionTestUtils.getField(files,"uploads");
        assertThat(pool.awaitTermination(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var b=queue.find(UID,CHAT,id);
        assertThat(b.finished()).isTrue();
        assertThat(queue.retry(b,0)).isFalse();
        verify(client,never()).download(anyString(),any(),anyLong());
        verify(client,never()).sendMessage(anyLong(),anyString(),any(),any());
        verify(service,never()).action(any(),any(),anyString(),anyMap());
    }

    @Test void measuringAndChangedAmountNeverSubmitOrTriggerEvidenceAutomatically() {
        job.put("status","PUBLISHED");
        job.put("links",List.of(publication(true)));
        var quoteRequest=Map.<String,Object>of("jobId",J,"platform","TIKTOK");
        String next=uuid();
        when(service.action(UID,campaign(),"quote",quoteRequest))
                .thenReturn(Map.of("state","PENDING","unavailable",false))
                .thenReturn(Map.of("quoteId",Q,"capturedAt",Instant.now().toString(),"views",5000L,"amount",1750L))
                .thenReturn(Map.of("quoteId",next,"capturedAt",Instant.now().toString(),"views",6000L,"amount",2000L));
        var oldPay=Map.<String,Object>of("jobId",J,"platform","TIKTOK","quoteId",Q);
        when(service.action(UID,campaign(),"pay",oldPay)).thenThrow(
                new IllegalArgumentException("Сумма изменилась. Обновите расчёт и подтвердите заново"));
        start();
        select("Мой оффер");
        select("Мои задания");
        select("Выбрать ссылку");
        select("Выбрать для оплаты");
        assertThat(html).contains("Замер выполняется. Обновите расчёт");
        assertThat(markup.toString()).doesNotContain("Приложить запись","Зафиксировать и подать");
        verify(service,never()).action(any(),any(),eq("pay"),anyMap());
        select("Обновить расчёт");
        assertThat(html).contains("$17.50");
        var old=markup;
        select("Зафиксировать и подать");
        assertThat(html).contains("Сумма изменилась","подтвердите заново");
        assertThat(markup.toString()).doesNotContain("Зафиксировать и подать");
        select("Обновить расчёт");
        assertThat(html).contains("$20.00","6000");
        verify(service,times(1)).action(eq(UID),eq(campaign()),eq("pay"),anyMap());
        markup=old;
        select("Зафиксировать и подать");
        verify(service,times(1)).action(eq(UID),eq(campaign()),eq("pay"),anyMap());
        verify(service,never()).action(any(),any(),eq("recording"),anyMap());
    }

    @Test void approvedViewsAndCreditedAmountsAreSeparate() {
        customer();
        var stats=new HashMap<String,Object>();
        stats.putAll(Map.of("characterId",CH,"posts",5,"measured",4,"views",50,"average",13,
                "approved",2,"approvedViews",35,"creators",2,"fraud",1,"review",2));
        stats.putAll(Map.of("accrued",235,"credited",120,"seriesBonus",100));
        view.put("stats",List.of(stats));
        select("Мой оффер");
        select("Статистика");
        assertThat(html).contains("замеров 4","Одобрено 2","на проверке 2","фрод 1","до лимита 35",
                "Начислено $2.35","бонус $1.00","Зачислено $1.20").doesNotContain("оплачено","окупаемость");
    }
}
