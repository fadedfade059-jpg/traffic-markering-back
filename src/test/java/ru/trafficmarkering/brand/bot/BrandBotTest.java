package ru.trafficmarkering.brand.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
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
    private final BrandFiles files = new BrandFiles(new StudioProperties(),storage,client,profiles);
    private final BrandBot bot = new BrandBot(client,json,service,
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
    private JsonNode markup;
    private String html;
    private int messageId = 5;

    @BeforeEach void setup() {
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
        select("Взять ролик");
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
        job.put("status","SUBMITTED");
        job.put("selectedPlatform","INSTAGRAM");
        job.put("views",5500);
        select("Зафиксировать и подать");
        verify(service).action(UID,campaign(),"pay",Map.of("jobId",J,"platform","INSTAGRAM"));
        assertThat(html).contains("На модерации","5500");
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
                && req.getMinPaidViews()==20L && req.getBudgetKopecks()==5000L));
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
        verify(service).action(UID,campaign(),"character",Map.of("name","Обзоры игр"));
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
                    .thenReturn(Map.of("id",V)).thenThrow(new IllegalArgumentException("Этот ролик уже загружен"));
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
            verify(client,timeout(5000)).sendMessage(eq(CHAT),contains("Загружено: 1 · дубли: 1 · ошибки: 1"),any(),isNull());
            verify(service).action(UID,campaign(),"video",Map.of("key","video-key","characterId",CH,"title","Первый"));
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
            when(storage.presignUpload("proof.mp4","video/mp4","stats-recordings"))
                    .thenReturn(new FileStorage.PresignedUpload(put,"stats-recordings/proof.mp4"));
            doAnswer(inv -> Files.writeString((Path)inv.getArgument(1),"fake")).when(client).download(anyString(),any(),anyLong());
            input(Map.of("video",Map.of("file_id","recording"),"caption","1234"));
            verify(service).action(UID,campaign(),"pay",Map.of("jobId",J,"platform","TIKTOK","claimedViews",1234L,
                    "recordingKey","stats-recordings/proof.mp4"));
        } finally {
            server.stop(0);
        }
    }

    @Test void remindersAreGroupedAndDoNotGoToAnotherUser() {
        var jdbc = mock(JdbcTemplate.class);
        var reminders = new BrandReminders(jdbc,client,profiles);
        reminders.remind();
        verifyNoInteractions(jdbc);
        when(client.enabled()).thenReturn(true);
        Map<String,Object> first = Map.of("creator_id",UID,"id",UUID.randomUUID(),"campaign_id",campaign(),
                "expires_at",Timestamp.from(Instant.now().plusSeconds(1200)),"telegram_id",CHAT);
        var other = new HashMap<>(first);
        other.put("telegram_id",56L);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(first,first,other));
        reminders.remind();
        verify(client).sendMessage(eq(CHAT),contains("брони"),any(),isNull());
        verify(client,never()).sendMessage(eq(56L),anyString(),any(),any());
        assertThat(markup.toString()).contains("Задание 1","Задание 2");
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
}
