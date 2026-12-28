package ru.trafficmarkering.service.application.impl;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.FraudProperties;
import ru.trafficmarkering.dto.application.ApplicationCreateRequestDTO;
import ru.trafficmarkering.dto.application.ApplicationDTO;
import ru.trafficmarkering.dto.application.ApplicationStatusUpdateRequestDTO;
import ru.trafficmarkering.dto.application.ApplicationVideoRequestDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationStatus;
import ru.trafficmarkering.model.application.ApplicationViewSnapshot;
import ru.trafficmarkering.model.moderation.Moderator;
import ru.trafficmarkering.model.application.Platform;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.campaign.CampaignStatus;
import ru.trafficmarkering.model.social.SocialAccount;
import ru.trafficmarkering.repository.ApplicationDeleter;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.GetterCreatorProfile;
import ru.trafficmarkering.repository.GetterSocialAccount;
import ru.trafficmarkering.repository.GetterViewSnapshot;
import ru.trafficmarkering.repository.SaverApplication;
import ru.trafficmarkering.repository.SaverViewSnapshot;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.campaign.CampaignAccrualService;
import ru.trafficmarkering.model.fraud.TrustLevel;
import ru.trafficmarkering.service.fraud.CreatorTrustService;
import ru.trafficmarkering.service.fraud.FraudCheckService;
import ru.trafficmarkering.service.http.ShortLinkResolver;
import ru.trafficmarkering.service.application.video.VideoValidationChain;
import ru.trafficmarkering.service.scrape.ScrapeCreatorsApi;
import ru.trafficmarkering.service.social.SocialIntegration;
import ru.trafficmarkering.service.topgift.TopgiftRegistry;
import ru.trafficmarkering.service.views.CapturedViews;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ApplicationServiceImplTest {

    private static final String YOUTUBE_URL = "https://www.youtube.com/shorts/dQw4w9WgXcQ";
    private static final String STATS_KEY = "stats-recordings/stats.mp4";

    private final GetterApplication getterApplication = mock(GetterApplication.class);
    private final SaverApplication saverApplication = mock(SaverApplication.class);
    private final ApplicationDeleter applicationDeleter = mock(ApplicationDeleter.class);
    private final GetterCampaign getterCampaign = mock(GetterCampaign.class);
    private final GetterCreatorProfile getterCreatorProfile = mock(GetterCreatorProfile.class);
    private final GetterSocialAccount getterSocialAccount = mock(GetterSocialAccount.class);
    private final CurrentUserService currentUserService = mock(CurrentUserService.class);
    private final CampaignAccrualService campaignAccrualService = mock(CampaignAccrualService.class);
    private final GetterViewSnapshot getterViewSnapshot = mock(GetterViewSnapshot.class);
    private final SaverViewSnapshot saverViewSnapshot = mock(SaverViewSnapshot.class);
    private final ShortLinkResolver shortLinkResolver = new ShortLinkResolver();
    private final CreatorTrustService creatorTrustService = mock(CreatorTrustService.class);
    private final FraudCheckService fraudCheckService = mock(FraudCheckService.class);
    private final ScrapeCreatorsApi scrapeCreatorsApi = mock(ScrapeCreatorsApi.class);
    private final ru.trafficmarkering.service.notify.ApplicationNotifications notifications =
            mock(ru.trafficmarkering.service.notify.ApplicationNotifications.class);

    private final ru.trafficmarkering.service.views.ViewsSyncService viewsSyncService =
            mock(ru.trafficmarkering.service.views.ViewsSyncService.class);
    private final TopgiftRegistry topgiftRegistry = mock(TopgiftRegistry.class);

    private final ApplicationServiceImpl service = new ApplicationServiceImpl(
            getterApplication, saverApplication, applicationDeleter, getterCampaign, getterCreatorProfile,
            currentUserService, campaignAccrualService, getterViewSnapshot,
            saverViewSnapshot, creatorTrustService, fraudCheckService,
            new VideoValidationChain(getterApplication, getterSocialAccount, shortLinkResolver, scrapeCreatorsApi,
                    new SocialIntegration(false)),
            notifications, new PlacementDtos(mock(ru.trafficmarkering.service.storage.FileStorage.class)),
            viewsSyncService, topgiftRegistry, new FraudProperties(), mock(ru.trafficmarkering.brand.BrandBilling.class));

    {
        when(creatorTrustService.levelOf(any())).thenReturn(TrustLevel.NEW);
        when(viewsSyncService.captureNow(any())).thenReturn(captured(5_000L));
    }

    @Test
    void cannotCreateOrdinaryDraftForBrandCampaign() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        campaign.setBrandAccounts(true);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));
        ApplicationCreateRequestDTO request = new ApplicationCreateRequestDTO();
        request.setCampaignId(campaign.getId());
        org.junit.jupiter.api.Assertions.assertThrows(ResponseStatusException.class, () -> service.apply(request));
        org.mockito.Mockito.verifyNoInteractions(saverApplication);
    }

    @Test
    void apply_rejectsBlockedCreator() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));
        when(creatorTrustService.levelOf(creator.getId())).thenReturn(TrustLevel.BLOCKED);

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.apply(request(campaign, YOUTUBE_URL)));

        assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
        verify(saverApplication, never()).save(any());
    }

    private final User customer = User.builder().id(1L).name("Заказчик").role(Role.CUSTOMER).build();
    private final User creator = User.builder().id(2L).name("Креатор").role(Role.CREATOR).build();
    private final User manager = User.builder().id(3L).name("Менеджер").role(Role.ADMIN).build();

    @Test
    void apply_rejectsVideoFromPlatformCampaignDoesNotAccept() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.TIKTOK, Platform.INSTAGRAM));
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.apply(request(campaign, YOUTUBE_URL)));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("YouTube Shorts"));
        assertTrue(error.getReason().contains("Instagram, TikTok"));
        verify(saverApplication, never()).save(any());
        verify(getterSocialAccount, never()).getActiveByUserIdAndPlatform(any(), any());
    }

    @Test
    void apply_acceptsVideoFromCampaignPlatform() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterSocialAccount.getActiveByUserIdAndPlatform(creator.getId(), Platform.YOUTUBE_SHORTS))
                .thenReturn(Optional.of(new SocialAccount()));
        when(getterApplication.getActiveByVideoKey(anyString())).thenReturn(Optional.empty());
        when(getterApplication.existsByPublicId(anyString())).thenReturn(false);
        when(getterCreatorProfile.getByUserId(creator.getId())).thenReturn(Optional.empty());
        UUID applicationId = UUID.randomUUID();
        when(saverApplication.save(any())).thenAnswer(invocation -> {
            Application application = invocation.getArgument(0);
            application.setId(applicationId);
            return application;
        });

        ApplicationDTO saved = service.apply(request(campaign, YOUTUBE_URL));

        assertEquals("YOUTUBE_SHORTS", saved.platform());
        assertEquals(campaign.getId(), saved.campaignId());
        verify(saverApplication).save(any());
        var order = inOrder(viewsSyncService, topgiftRegistry, notifications);
        order.verify(viewsSyncService).captureNow(applicationId);
        order.verify(topgiftRegistry).claim(campaign.getId(), applicationId, YOUTUBE_URL, null);
        order.verify(notifications).submitted(any());
    }

    @Test
    void apply_rejectsWhenOfferHasNotStarted() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        campaign.setStartsAt(Instant.now().plus(1, ChronoUnit.DAYS));
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.apply(request(campaign, YOUTUBE_URL)));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("начнёт принимать отклики"));
        verify(saverApplication, never()).save(any());
    }

    @Test
    void apply_rejectsWhenOfferHasEnded() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        campaign.setEndsAt(Instant.now().minus(1, ChronoUnit.HOURS));
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.apply(request(campaign, YOUTUBE_URL)));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("истёк"));
        verify(saverApplication, never()).save(any());
    }

    @Test
    void apply_rejectsWhenCreatorReachedVideoLimit() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        campaign.setMaxVideosPerCreator(2);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterApplication.countActiveByCampaignIdAndCreatorId(campaign.getId(), creator.getId())).thenReturn(2L);

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.apply(request(campaign, YOUTUBE_URL)));

        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertTrue(error.getReason().contains("не больше 2 роликов"));
        verify(saverApplication, never()).save(any());
    }

    @Test
    void apply_acceptsWithinPeriodAndUnderVideoLimit() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        campaign.setStartsAt(Instant.now().minus(1, ChronoUnit.DAYS));
        campaign.setEndsAt(Instant.now().plus(1, ChronoUnit.DAYS));
        campaign.setMaxVideosPerCreator(2);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterApplication.countActiveByCampaignIdAndCreatorId(campaign.getId(), creator.getId())).thenReturn(1L);
        when(getterSocialAccount.getActiveByUserIdAndPlatform(creator.getId(), Platform.YOUTUBE_SHORTS))
                .thenReturn(Optional.of(new SocialAccount()));
        when(getterApplication.getActiveByVideoKey(anyString())).thenReturn(Optional.empty());
        when(getterApplication.existsByPublicId(anyString())).thenReturn(false);
        when(getterCreatorProfile.getByUserId(creator.getId())).thenReturn(Optional.empty());
        when(saverApplication.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        ApplicationDTO saved = service.apply(request(campaign, YOUTUBE_URL));

        assertEquals(campaign.getId(), saved.campaignId());
        verify(saverApplication).save(any());
    }

    @Test
    void apply_withoutVideoTakesOfferInProgress() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterApplication.getInProgress(campaign.getId(), creator.getId())).thenReturn(Optional.empty());
        when(getterApplication.existsByPublicId(anyString())).thenReturn(false);
        when(getterCreatorProfile.getByUserId(creator.getId())).thenReturn(Optional.empty());
        when(saverApplication.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        ApplicationDTO saved = service.apply(request(campaign, null));

        assertEquals("IN_PROGRESS", saved.status());
        assertNull(saved.videoUrl());
        assertNull(saved.platform());
        verify(getterSocialAccount, never()).getActiveByUserIdAndPlatform(any(), any());
        verifyNoInteractions(topgiftRegistry);
    }

    @Test
    void apply_withoutVideoReturnsExistingWorkInProgress() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application existing = inProgress(campaign);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getById(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterApplication.getInProgress(campaign.getId(), creator.getId())).thenReturn(Optional.of(existing));
        when(getterCreatorProfile.getByUserId(creator.getId())).thenReturn(Optional.empty());

        ApplicationDTO result = service.apply(request(campaign, "  "));

        assertEquals(existing.getId(), result.id());
        verify(saverApplication, never()).save(any());
    }

    @Test
    void apply_oauthChecksActualCaptureBeforeRegistryOrNotifications() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        campaign.setMinPaidViews(5_000L);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));
        when(getterSocialAccount.getActiveByUserIdAndPlatform(creator.getId(), Platform.YOUTUBE_SHORTS))
                .thenReturn(Optional.of(new SocialAccount()));
        UUID id = UUID.randomUUID();
        when(saverApplication.save(any())).thenAnswer(invocation -> {
            Application application = invocation.getArgument(0);
            application.setId(id);
            return application;
        });
        when(viewsSyncService.captureNow(id)).thenReturn(captured(3_820L));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.apply(request(campaign, YOUTUBE_URL)));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("3820"));
        assertTrue(error.getReason().contains("5000"));
        verifyNoInteractions(topgiftRegistry, notifications);
    }

    @Test
    void attachVideo_oldViewsCannotOverrideLowerFinalCapture() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        campaign.setMinPaidViews(5_000L);
        Application application = inProgress(campaign);
        application.setViews(8_000L);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));
        when(getterSocialAccount.getActiveByUserIdAndPlatform(creator.getId(), Platform.YOUTUBE_SHORTS))
                .thenReturn(Optional.of(new SocialAccount()));
        when(viewsSyncService.captureNow(application.getId())).thenReturn(captured(4_999L));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.attachVideo(application.getId(), ApplicationVideoRequestDTO.builder()
                        .videoUrl(YOUTUBE_URL).statsRecordingKey(STATS_KEY).build()));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("4999"));
        verify(getterCampaign).getByIdForShare(campaign.getId());
        verifyNoInteractions(topgiftRegistry, notifications);
    }

    @Test
    void attachVideo_restrictedAccountCannotSubmitAboveItsPayableCap() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        campaign.setMinPaidViews(60_000L);
        Application application = inProgress(campaign);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(creatorTrustService.levelOf(creator.getId())).thenReturn(TrustLevel.RESTRICTED);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));
        when(getterSocialAccount.getActiveByUserIdAndPlatform(creator.getId(), Platform.YOUTUBE_SHORTS))
                .thenReturn(Optional.of(new SocialAccount()));
        when(viewsSyncService.captureNow(application.getId())).thenReturn(captured(70_000L));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.attachVideo(application.getId(), ApplicationVideoRequestDTO.builder()
                        .videoUrl(YOUTUBE_URL).statsRecordingKey(STATS_KEY).build()));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertTrue(error.getReason().contains("лимит"));
        verifyNoInteractions(topgiftRegistry, notifications);
    }

    @Test
    void attachVideo_sendsWorkToReview() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        campaign.setMinPaidViews(5_000L);
        Application application = inProgress(campaign);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));
        when(getterSocialAccount.getActiveByUserIdAndPlatform(creator.getId(), Platform.YOUTUBE_SHORTS))
                .thenReturn(Optional.of(new SocialAccount()));
        when(getterApplication.getActiveByVideoKey(anyString())).thenReturn(Optional.empty());
        when(getterCreatorProfile.getByUserId(creator.getId())).thenReturn(Optional.empty());

        ApplicationDTO result = service.attachVideo(application.getId(),
                ApplicationVideoRequestDTO.builder().videoUrl(YOUTUBE_URL).statsRecordingKey(STATS_KEY).comment(" Готово ").build());

        assertEquals("PENDING", result.status());
        assertEquals("YOUTUBE_SHORTS", result.platform());
        assertEquals(YOUTUBE_URL, result.videoUrl());
        assertEquals("Готово", result.comment());
        assertNotNull(application.getSubmittedAt());
        assertFalse(application.submittedBySnapshot());
        assertEquals(STATS_KEY, application.getStatsRecordingKey());
        verify(saverApplication).save(application);
        // просмотры фиксируются один раз — при подаче
        verify(viewsSyncService).captureNow(application.getId());
        verify(topgiftRegistry).claim(campaign.getId(), application.getId(), YOUTUBE_URL, null);
    }

    @Test
    void attachVideo_conflictWithBotStopsSubmissionBeforeNotifications() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = inProgress(campaign);
        Instant publishedAt = Instant.now().minus(1, ChronoUnit.HOURS);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));
        when(getterSocialAccount.getActiveByUserIdAndPlatform(creator.getId(), Platform.YOUTUBE_SHORTS))
                .thenReturn(Optional.of(new SocialAccount()));
        when(viewsSyncService.captureNow(application.getId())).thenAnswer(invocation -> {
            application.setVideoPublishedAt(publishedAt);
            return captured(5_000L);
        });
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT)).when(topgiftRegistry)
                .claim(campaign.getId(), application.getId(), YOUTUBE_URL, publishedAt);

        ResponseStatusException conflict = assertThrows(ResponseStatusException.class,
                () -> service.attachVideo(application.getId(), ApplicationVideoRequestDTO.builder()
                        .videoUrl(YOUTUBE_URL).statsRecordingKey(STATS_KEY).build()));

        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        verifyNoInteractions(notifications);
    }

    @Test
    void attachVideo_failsWhenViewsCannotBeCaptured() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = inProgress(campaign);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));
        when(getterSocialAccount.getActiveByUserIdAndPlatform(creator.getId(), Platform.YOUTUBE_SHORTS))
                .thenReturn(Optional.of(new SocialAccount()));
        when(getterApplication.getActiveByVideoKey(anyString())).thenReturn(Optional.empty());
        when(viewsSyncService.captureNow(application.getId()))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Площадка не отдала просмотры ролика"));

        assertThrows(ResponseStatusException.class, () -> service.attachVideo(application.getId(),
                ApplicationVideoRequestDTO.builder().videoUrl(YOUTUBE_URL).statsRecordingKey(STATS_KEY).build()));

        verify(notifications, never()).submitted(any());
        verifyNoInteractions(topgiftRegistry);
    }

    @Test
    void attachVideo_requiresStatsRecording() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = inProgress(campaign);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.attachVideo(application.getId(),
                        ApplicationVideoRequestDTO.builder().videoUrl(YOUTUBE_URL).build()));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertEquals(ApplicationStatus.IN_PROGRESS, application.getStatus());
        verify(saverApplication, never()).save(any());
    }

    @Test
    void attachVideo_rejectsForeignStatsKey() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = inProgress(campaign);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.attachVideo(application.getId(), ApplicationVideoRequestDTO.builder()
                        .videoUrl(YOUTUBE_URL).statsRecordingKey("campaign-photos/x.mp4").build()));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        verify(saverApplication, never()).save(any());
    }

    @Test
    void attachVideo_rejectsWorkAlreadyWithVideo() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = inProgress(campaign);
        application.setStatus(ApplicationStatus.PENDING);
        when(currentUserService.require(Role.CREATOR)).thenReturn(creator);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.attachVideo(application.getId(),
                        ApplicationVideoRequestDTO.builder().videoUrl(YOUTUBE_URL).statsRecordingKey(STATS_KEY).build()));

        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        verify(saverApplication, never()).save(any());
    }

    @Test
    void updateStatus_rejectsWorkWithoutVideo() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = inProgress(campaign);
        when(currentUserService.require(Role.CUSTOMER)).thenReturn(customer);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.updateStatus(application.getId(),
                        new ApplicationStatusUpdateRequestDTO(ApplicationStatus.APPROVED, null)));

        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        verify(saverApplication, never()).save(any());
    }

    @Test
    void moderate_approvesPendingVideoAndStartsAccrual() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = pending(campaign);
        when(currentUserService.require(Role.ADMIN)).thenReturn(manager);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));

        ApplicationDTO moderated = service.moderate(application.getId(),
                new ApplicationStatusUpdateRequestDTO(ApplicationStatus.APPROVED, null));

        assertEquals("APPROVED", moderated.status());
        assertEquals(manager, application.getModeratedBy());
        assertTrue(application.isAccruable());
        verify(campaignAccrualService).recalculate(campaign);
    }

    @Test
    void reducedApprovalRequiresValidTermsAndSurvivesDtoCopies() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = pending(campaign);
        UUID id = application.getId();
        Moderator moderator = Moderator.builder().username("tester").build();
        when(getterApplication.getById(id)).thenReturn(Optional.of(application));
        assertThrows(ResponseStatusException.class, () -> service.approveWithReduction(id, 0, "test", moderator));
        assertThrows(ResponseStatusException.class, () -> service.approveWithReduction(id, 100, "test", moderator));
        assertThrows(ResponseStatusException.class, () -> service.approveWithReduction(id, 20, " ", moderator));
        assertThrows(ResponseStatusException.class, () -> service.approveWithReduction(id, 20, "a".repeat(501), moderator));
        verify(saverApplication, never()).save(any());
        service.approveWithReduction(id, 20, "  Короткая вставка ", moderator);
        ApplicationDTO dto = ApplicationDTO.from(application, null).withPlacement(null)
                .withStatsRecording("link").forCreator();
        assertEquals("APPROVED", dto.status());
        assertEquals(20, dto.payoutReductionPercent());
        assertEquals("Короткая вставка", dto.payoutReductionReason());
        assertNull(dto.rejectionReason());
        assertNull(dto.moderatedByName());
        assertEquals(moderator, application.getModeratedByModerator());
        verify(campaignAccrualService).recalculate(campaign);
        assertThrows(ResponseStatusException.class, () -> service.approveWithReduction(id, 30, "test", moderator));
        assertEquals(20, application.getPayoutReductionPercent());
    }

    @Test
    void moderate_requiresRejectionReason() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = pending(campaign);
        when(currentUserService.require(Role.ADMIN)).thenReturn(manager);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.moderate(application.getId(),
                        new ApplicationStatusUpdateRequestDTO(ApplicationStatus.REJECTED, "  ")));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        assertEquals(ApplicationStatus.PENDING, application.getStatus());
        verify(saverApplication, never()).save(any());
    }

    @Test
    void moderate_keepsRejectionReasonForCreator() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = pending(campaign);
        when(currentUserService.require(Role.ADMIN)).thenReturn(manager);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));

        ApplicationDTO moderated = service.moderate(application.getId(),
                new ApplicationStatusUpdateRequestDTO(ApplicationStatus.REJECTED, " Ролик не по брифу "));

        assertEquals("REJECTED", moderated.status());
        assertEquals("Ролик не по брифу", moderated.rejectionReason());
    }

    @Test
    void moderate_refusesAlreadyDecidedApplication() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = pending(campaign);
        application.setStatus(ApplicationStatus.APPROVED);
        when(currentUserService.require(Role.ADMIN)).thenReturn(manager);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.moderate(application.getId(),
                        new ApplicationStatusUpdateRequestDTO(ApplicationStatus.REJECTED, "Поздно")));

        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        verify(saverApplication, never()).save(any());
    }

    @Test
    void updateStatus_customerRejectionNeedsReason() {
        Campaign campaign = activeCampaign(EnumSet.of(Platform.YOUTUBE_SHORTS));
        Application application = pending(campaign);
        when(currentUserService.require(Role.CUSTOMER)).thenReturn(customer);
        when(getterApplication.getById(application.getId())).thenReturn(Optional.of(application));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.updateStatus(application.getId(),
                        new ApplicationStatusUpdateRequestDTO(ApplicationStatus.REJECTED, null)));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        verify(saverApplication, never()).save(any());
    }

    private Application pending(Campaign campaign) {
        Application application = inProgress(campaign);
        application.setPlatform(Platform.YOUTUBE_SHORTS);
        application.setVideoUrl(YOUTUBE_URL);
        application.setStatus(ApplicationStatus.PENDING);
        return application;
    }

    private static CapturedViews captured(long views) {
        return new CapturedViews(ApplicationViewSnapshot.builder().views(views).build());
    }

    private Application inProgress(Campaign campaign) {
        when(getterCampaign.getByIdForShare(campaign.getId())).thenReturn(Optional.of(campaign));
        return Application.builder()
                .id(UUID.randomUUID())
                .publicId("APP00001")
                .campaign(campaign)
                .creator(creator)
                .status(ApplicationStatus.IN_PROGRESS)
                .build();
    }

    private Campaign activeCampaign(Set<Platform> platforms) {
        return Campaign.builder()
                .id(UUID.randomUUID())
                .publicId("CAMP0001")
                .customer(customer)
                .title("Интеграция")
                .description("Снять ролик")
                .ratePerThousandKopecks(350_00L)
                .budgetKopecks(10_000_00L)
                .status(CampaignStatus.ACTIVE)
                .platforms(platforms)
                .build();
    }

    private ApplicationCreateRequestDTO request(Campaign campaign, String videoUrl) {
        return ApplicationCreateRequestDTO.builder()
                .campaignId(campaign.getId())
                .videoUrl(videoUrl)
                .statsRecordingKey(videoUrl != null ? STATS_KEY : null)
                .build();
    }
}
