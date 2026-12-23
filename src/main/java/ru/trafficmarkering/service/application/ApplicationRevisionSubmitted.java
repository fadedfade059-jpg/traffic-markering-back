package ru.trafficmarkering.service.application;

import java.util.UUID;

/** После фиксации новой записи модерация может снова выдать заявку. */
public record ApplicationRevisionSubmitted(UUID applicationId) {}
