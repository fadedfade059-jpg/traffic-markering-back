package ru.trafficmarkering.dto.admin;

import java.time.Instant;

/** Период ограничивает клики. Все последующие действия относятся к той же группе регистраций. */
public record TrafficLinkDTO(String code, String name, boolean enabled, Instant createdAt,
                             long totalVisits, long periodVisits, TrafficFunnel funnel, String telegramUrl) {

    public TrafficLinkDTO withBot(String username) {
        if (username == null || !username.matches("[a-zA-Z0-9_]{5,32}")) {
            return this;
        }
        return new TrafficLinkDTO(code, name, enabled, createdAt, totalVisits, periodVisits, funnel,
                "https://t.me/" + username + "?start=src_" + code);
    }

    /** Счётчики людей и объектов разделены. Знаменатель конверсии в регистрацию — periodVisits. */
    public record TrafficFunnel(long creatorRegistrations, long advertiserRegistrations,
                                long telegramCreators, long telegramAdvertisers,
                                long returnedCreators, long returnedAdvertisers,
                                long creatorsWithAccounts, long creatorsWithApplications,
                                long creatorsWithVideos, long creatorsWithApprovedVideos,
                                long submittedVideos, long approvedVideos, long videoViews,
                                long advertisersWithCampaigns, long advertisersWithActiveCampaigns,
                                long campaigns, long activeCampaigns, long campaignVideos, long campaignViews,
                                long invitedCreators, long activatedCreators,
                                long invitedAdvertisers, long activatedAdvertisers) {
        public static final TrafficFunnel EMPTY = new TrafficFunnel(
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }
}
