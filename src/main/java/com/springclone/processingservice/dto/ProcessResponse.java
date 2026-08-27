package com.springclone.processingservice.dto;

public record ProcessResponse(
    String publicUrl,
    String title,
    String channel,
    long durationSeconds,
    String thumbnailUrl
) {}
