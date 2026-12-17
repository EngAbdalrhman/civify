package com.app.civify.talent;

import com.app.civify.controller.annotations.ApiV1Controller;
import com.app.civify.security.UserPrincipal;
import com.app.civify.security.annotation.CivifyAuthorization;
import com.app.civify.util.CommonResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.UUID;

@ApiV1Controller
@RequestMapping("/talent")
@ConditionalOnProperty(prefix="civify.talent", name={"enabled","pilot"}, havingValue="true")
@RequiredArgsConstructor
public class TalentPilotController {
    private final TalentPilot pilot;
    private final ArchivePreview archive;

    @PostMapping(value="/me/recent/preview", consumes="multipart/form-data")
    public CommonResponse<?> recent(@AuthenticationPrincipal UserPrincipal user,
            @RequestParam("file") org.springframework.web.multipart.MultipartFile file) {
        if (user == null || !user.isEnabled())
            throw new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN);
        return CommonResponse.success(archive.recent(file));
    }

    @GetMapping("/dashboard")
    public CommonResponse<?> dashboard(@AuthenticationPrincipal UserPrincipal user) {
        return CommonResponse.success(pilot.dashboard(user.getId()));
    }

    @GetMapping("/me/archive")
    public CommonResponse<?> archive(@AuthenticationPrincipal UserPrincipal user) {
        return CommonResponse.success(archive.list(user.getId()));
    }

    @PostMapping("/me/archive/{id}/preview")
    public CommonResponse<?> preview(@AuthenticationPrincipal UserPrincipal user, @PathVariable long id) {
        return CommonResponse.success(archive.preview(user.getId(),id));
    }

    @PostMapping("/me/profile/publish")
    public CommonResponse<?> publish(@AuthenticationPrincipal UserPrincipal user, @Valid @RequestBody TalentPilot.Grant grant) {
        pilot.publish(user.getId(),grant);
        return CommonResponse.success(true);
    }

    @PutMapping("/me/publication")
    public CommonResponse<?> update(@AuthenticationPrincipal UserPrincipal user, @Valid @RequestBody TalentPilot.Grant grant) {
        pilot.update(user.getId(),grant);
        return CommonResponse.success(true);
    }

    @DeleteMapping("/me/publication")
    public CommonResponse<?> withdraw(@AuthenticationPrincipal UserPrincipal user) {
        pilot.withdraw(user.getId(),false);
        return CommonResponse.success(true);
    }

    @GetMapping("/me/recommendations")
    public CommonResponse<?> recommendations(@AuthenticationPrincipal UserPrincipal user) {
        return CommonResponse.success(pilot.recommendations(user.getId()));
    }

    @PostMapping("/me/sharing")
    public CommonResponse<?> share(@AuthenticationPrincipal UserPrincipal user, @Valid @RequestBody TalentPilot.Sharing request) {
        pilot.share(user.getId(),request);
        return CommonResponse.success(true);
    }

    @DeleteMapping("/me/sharing")
    public CommonResponse<?> hide(@AuthenticationPrincipal UserPrincipal user) {
        pilot.hide(user.getId());
        return CommonResponse.success(true);
    }

    @DeleteMapping("/me/profile")
    public CommonResponse<?> delete(@AuthenticationPrincipal UserPrincipal user) {
        pilot.withdraw(user.getId(),true);
        return CommonResponse.success(true);
    }

    @PostMapping("/companies")
    public CommonResponse<?> register(@AuthenticationPrincipal UserPrincipal user, @Valid @RequestBody TalentPilot.Registration registration) {
        pilot.register(user.getId(),registration);
        return CommonResponse.success(true);
    }

    @GetMapping("/admin/companies")
    @CivifyAuthorization(permission="TALENT.VERIFY")
    public CommonResponse<?> companies() {
        return CommonResponse.success(pilot.companies());
    }

    @PostMapping("/admin/decision")
    @CivifyAuthorization(permission="TALENT.VERIFY")
    public CommonResponse<?> decide(@AuthenticationPrincipal UserPrincipal user, @Valid @RequestBody TalentPilot.Decision decision) {
        pilot.decide(user.getId(),decision);
        return CommonResponse.success(true);
    }

    @PostMapping("/jobs")
    public CommonResponse<?> job(@AuthenticationPrincipal UserPrincipal user, @Valid @RequestBody TalentPilot.Criteria criteria) {
        return CommonResponse.success(pilot.createJob(user.getId(),criteria));
    }

    @GetMapping("/jobs/{id}/matches")
    public CommonResponse<?> results(@AuthenticationPrincipal UserPrincipal user, @PathVariable UUID id) {
        return CommonResponse.success(pilot.results(user.getId(),id));
    }

    @PostMapping("/contacts")
    public CommonResponse<?> act(@AuthenticationPrincipal UserPrincipal user, @Valid @RequestBody TalentPilot.Action request) {
        pilot.act(user.getId(),request);
        return CommonResponse.success(true);
    }

    @PostMapping("/me/respond")
    public CommonResponse<?> respond(@AuthenticationPrincipal UserPrincipal user, @Valid @RequestBody TalentPilot.Action request) {
        pilot.respond(user.getId(),request);
        return CommonResponse.success(true);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<CommonResponse<Void>> rejected(ResponseStatusException ex) {
        return ResponseEntity.status(ex.getStatusCode()).body(CommonResponse.error("Talent request rejected"));
    }
}
