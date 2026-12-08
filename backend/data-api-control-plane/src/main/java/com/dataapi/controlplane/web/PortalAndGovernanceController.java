package com.dataapi.controlplane.web;

import com.dataapi.common.model.ApiResponse;
import com.dataapi.controlplane.security.AuthorizationService;
import com.dataapi.controlplane.service.ConsumerAppService;
import com.dataapi.controlplane.service.ConsumerAppService.IssuedCredentialView;
import com.dataapi.controlplane.service.GovernancePolicyService;
import com.dataapi.controlplane.service.SubscriptionService;
import com.dataapi.domain.entity.*;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class PortalAndGovernanceController {

    private final ConsumerAppService appService;
    private final SubscriptionService subscriptionService;
    private final GovernancePolicyService governancePolicyService;
    private final AuthorizationService authz;

    @Data
    public static class CreateAppReq {
        private String appCode;
        private String name;
        private String description;
        private String department;
    }

    @Data
    public static class ApplySubReq {
        private Long appId;
        private Long apiVersionId;
        private String applyReason;
        private Integer requestedQps;
        private Long requestedDailyQuota;
    }

    @Data
    public static class ApproveSubReq {
        private Integer approvedQps;
        private Long approvedDailyQuota;
        private Long approvedMonthlyQuota;
        private Boolean unlimitedQps;
        private Boolean unlimitedDailyQuota;
        private Boolean unlimitedMonthlyQuota;
        private String quotaMode;
        private String comment;
    }

    @Data
    public static class UpsertRateLimitReq {
        private Long workspaceId;
        private String targetType;
        private Long targetId;
        private int qpsLimit;
        private int burstCapacity;
        private boolean enabled = true;
    }

    @Data
    public static class UpsertCircuitBreakerReq {
        private Long workspaceId;
        private String targetType;
        private Long targetId;
        private String slidingWindowType;
        private int slidingWindowSize = 20;
        private int minimumNumberOfCalls = 10;
        private BigDecimal failureRateThreshold;
        private BigDecimal slowCallRateThreshold;
        private Integer slowCallDurationMs;
        private int waitDurationInOpenMs = 30000;
        private int permittedCallsInHalfOpen = 5;
        private String fallbackType;
        private String fallbackPayload;
        private boolean enabled = true;
    }

    // --- Portal App & Credential APIs (strict Portal session + Consumer App ownership check) ---

    @GetMapping("/console-api/v1/consumer-apps")
    public ApiResponse<List<ConsumerApp>> listConsoleApps(@RequestParam(required = false) Long workspaceId) {
        SysUser user = authz.requireConsoleUser();
        var allowedWorkspaceIds = authz.resolveAuthorizedWorkspaceIds(user, workspaceId);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                appService.listAppsForWorkspaces(allowedWorkspaceIds));
    }

    @GetMapping("/portal-api/v1/apps")
    public ApiResponse<List<ConsumerApp>> listApps() {
        SysUser user = authz.requirePortalUser();
        List<ConsumerApp> apps = authz.isSuperAdmin(user)
                ? appService.listApps()
                : appService.listAppsByOwner(user.getId());
        return ApiResponse.ok(UUID.randomUUID().toString(), apps);
    }

    @PostMapping("/portal-api/v1/apps")
    public ApiResponse<ConsumerApp> createApp(@RequestBody CreateAppReq req) {
        SysUser user = authz.requirePortalUser();
        return ApiResponse.ok(UUID.randomUUID().toString(),
                appService.createApp(req.getAppCode(), req.getName(), req.getDescription(),
                        user.getId(), req.getDepartment(), user.getId()));
    }

    @GetMapping("/portal-api/v1/apps/{appId}/credentials")
    public ApiResponse<List<AppCredential>> listCredentials(@PathVariable Long appId) {
        authz.requirePortalAppOwner(appId);
        return ApiResponse.ok(UUID.randomUUID().toString(), appService.listCredentials(appId));
    }

    @PostMapping("/portal-api/v1/apps/{appId}/credentials")
    public ApiResponse<IssuedCredentialView> issueCredential(@PathVariable Long appId) {
        SysUser owner = authz.requirePortalAppOwner(appId);
        return ApiResponse.ok(UUID.randomUUID().toString(), appService.issueCredential(appId, owner.getId()));
    }

    @PostMapping("/portal-api/v1/credentials/{credId}/revoke")
    public ApiResponse<Void> revokeCredential(@PathVariable Long credId) {
        authz.requirePortalCredentialOwner(credId);
        appService.revokeCredential(credId);
        return ApiResponse.ok(UUID.randomUUID().toString(), null);
    }

    // --- Portal & Console Subscription APIs ---

    @PostMapping("/portal-api/v1/subscriptions")
    public ApiResponse<Subscription> applySubscription(@RequestBody ApplySubReq req) {
        SysUser owner = authz.requirePortalAppOwner(req.getAppId());
        return ApiResponse.ok(UUID.randomUUID().toString(),
                subscriptionService.apply(req.getAppId(), req.getApiVersionId(), req.getApplyReason(),
                        req.getRequestedQps(), req.getRequestedDailyQuota(), owner.getId()));
    }

    @GetMapping("/console-api/v1/subscriptions")
    public ApiResponse<List<Subscription>> listSubscriptions(@RequestParam(required = false) Long workspaceId,
                                                             @RequestParam(required = false) String status) {
        SysUser user = authz.requireConsoleUser();
        var allowedWorkspaces = authz.resolveAuthorizedWorkspaceIds(user, workspaceId);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                subscriptionService.listForWorkspaces(allowedWorkspaces, status));
    }

    @PostMapping("/console-api/v1/subscriptions/{id}/approve")
    public ApiResponse<Subscription> approveSubscription(@PathVariable Long id, @RequestBody ApproveSubReq req) {
        SysUser approver = authz.requireSubscriptionApprover(id);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                subscriptionService.approve(id,
                        req.getApprovedQps(), req.getApprovedDailyQuota(), req.getApprovedMonthlyQuota(),
                        Boolean.TRUE.equals(req.getUnlimitedQps()),
                        Boolean.TRUE.equals(req.getUnlimitedDailyQuota()),
                        Boolean.TRUE.equals(req.getUnlimitedMonthlyQuota()),
                        req.getQuotaMode(), req.getComment(), approver.getId()));
    }

    @PostMapping("/console-api/v1/subscriptions/{id}/reject")
    public ApiResponse<Subscription> rejectSubscription(@PathVariable Long id,
                                                        @RequestParam(required = false) String comment) {
        SysUser approver = authz.requireSubscriptionApprover(id);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                subscriptionService.reject(id, comment, approver.getId()));
    }

    @PostMapping("/console-api/v1/subscriptions/{id}/revoke")
    public ApiResponse<Subscription> revokeSubscription(@PathVariable Long id, @RequestParam(required = false) String comment) {
        SysUser approver = authz.requireSubscriptionApprover(id);
        return ApiResponse.ok(UUID.randomUUID().toString(), subscriptionService.revoke(id, comment, approver.getId()));
    }

    // --- Console Governance Policy APIs (strict target-resolved WORKSPACE_ADMIN or SUPER_ADMIN) ---

    @GetMapping("/console-api/v1/governance/rate-limits")
    public ApiResponse<List<RateLimitPolicy>> listRateLimits(@RequestParam(required = false) Long workspaceId) {
        SysUser user = authz.requireConsoleUser();
        var allowedWorkspaces = authz.resolveAuthorizedWorkspaceIds(user, workspaceId);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                governancePolicyService.listRateLimitPolicies(allowedWorkspaces));
    }

    @PutMapping("/console-api/v1/governance/rate-limits")
    public ApiResponse<RateLimitPolicy> upsertRateLimit(@RequestBody UpsertRateLimitReq req) {
        var resolved = authz.authorizeGovernanceTarget(
                req.getTargetType(), req.getTargetId(), AuthorizationService.ADMIN_ONLY);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                governancePolicyService.upsertRateLimit(resolved.ownerWorkspaceId(), resolved.targetType(), resolved.targetId(),
                        req.getQpsLimit(), req.getBurstCapacity(), req.isEnabled(), resolved.operator().getId()));
    }

    @GetMapping("/console-api/v1/governance/circuit-breakers")
    public ApiResponse<List<CircuitBreakerPolicy>> listCircuitBreakers(@RequestParam(required = false) Long workspaceId) {
        SysUser user = authz.requireConsoleUser();
        var allowedWorkspaces = authz.resolveAuthorizedWorkspaceIds(user, workspaceId);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                governancePolicyService.listCircuitBreakerPolicies(allowedWorkspaces));
    }

    @PutMapping("/console-api/v1/governance/circuit-breakers")
    public ApiResponse<CircuitBreakerPolicy> upsertCircuitBreaker(@RequestBody UpsertCircuitBreakerReq req) {
        var resolved = authz.authorizeGovernanceTarget(
                req.getTargetType(), req.getTargetId(), AuthorizationService.ADMIN_ONLY);
        return ApiResponse.ok(UUID.randomUUID().toString(),
                governancePolicyService.upsertCircuitBreaker(
                        resolved.ownerWorkspaceId(), resolved.targetType(), resolved.targetId(),
                        req.getSlidingWindowType(), req.getSlidingWindowSize(), req.getMinimumNumberOfCalls(),
                        req.getFailureRateThreshold(), req.getSlowCallRateThreshold(), req.getSlowCallDurationMs(),
                        req.getWaitDurationInOpenMs(), req.getPermittedCallsInHalfOpen(),
                        req.getFallbackType(), req.getFallbackPayload(), req.isEnabled(), resolved.operator().getId()));
    }
}
