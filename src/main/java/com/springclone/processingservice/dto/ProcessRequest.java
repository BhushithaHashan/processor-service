package com.springclone.processingservice.dto;

import jakarta.validation.constraints.NotBlank;

public record ProcessRequest(
    @NotBlank String videoId,
    @NotBlank String youtubeUrl
) {}
