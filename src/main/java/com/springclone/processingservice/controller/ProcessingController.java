package com.springclone.processingservice.controller;

import com.springclone.processingservice.dto.ProcessRequest;
import com.springclone.processingservice.dto.ProcessResponse;
import com.springclone.processingservice.service.ProcessingService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/process")
public class ProcessingController {

    private final ProcessingService processingService;

    public ProcessingController(ProcessingService processingService) {
        this.processingService = processingService;
    }

    @PostMapping
    public ResponseEntity<ProcessResponse> processVideo(@Valid @RequestBody ProcessRequest request) {
        ProcessResponse response = processingService.process(request);
        return ResponseEntity.ok(response);
    }
}
