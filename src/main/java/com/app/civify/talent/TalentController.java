package com.app.civify.talent;

import com.app.civify.controller.annotations.ApiV1Controller;
import com.app.civify.security.UserPrincipal;
import com.app.civify.util.CommonResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ApiV1Controller
@RequestMapping("/talent/me/profile")
@ConditionalOnProperty(name = "civify.talent.enabled", havingValue = "true")
@RequiredArgsConstructor
public class TalentController {
    private final TalentService service;

    @GetMapping
    public CommonResponse<TalentService.Profile> get(@AuthenticationPrincipal UserPrincipal user) {
        return CommonResponse.success(service.get(user.getId()));
    }

    @PostMapping("/import")
    public CommonResponse<TalentService.Facts> preview(@AuthenticationPrincipal UserPrincipal user,
            @Valid @RequestBody TalentService.Source source) {
        return CommonResponse.success(service.preview(user.getId(), source));
    }

    @PatchMapping
    public CommonResponse<TalentService.Version> save(@AuthenticationPrincipal UserPrincipal user,
            @Valid @RequestBody TalentService.Edit edit) {
        return CommonResponse.success(service.save(user.getId(), edit));
    }

    @PostMapping("/approve")
    public CommonResponse<TalentService.Version> approve(@AuthenticationPrincipal UserPrincipal user,
            @Valid @RequestBody TalentService.Approval request) {
        return CommonResponse.success(service.approve(user.getId(), request));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<CommonResponse<Void>> rejected(ResponseStatusException ex) {
        return ResponseEntity.status(ex.getStatusCode()).body(CommonResponse.error("Talent profile request rejected"));
    }
}
