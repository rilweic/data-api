package com.dataapi.controlplane.web;

import cn.dev33.satoken.stp.StpUtil;
import com.dataapi.common.model.ApiResponse;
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

    // --- Portal App & Credential APIs ---

    @GetMapping("/portal-api/v1/apps")
    public ApiResponse<List<ConsumerApp>> listApps() {
        StpUtil.checkLogin();
        return ApiResponse.ok(UUID.randomUUID().toString(), appService.listApps());
    }

    @PostMapping("/portal-api/v1/apps")
    public ApiResponse<ConsumerApp> createApp(@RequestBody CreateAppReq req) {
        long userId = StpUtil.getLoginIdAsLong();
        return ApiResponse.ok(UUID.randomUUID().toString(),
                appService.createApp(req.getAppCode(), req.getName(), req.getDescription(), userId, req.getDepartment(), userId));
    }

    @GetMapping("/portal-api/v1/apps/{appId}/credentials")
    public ApiResponse<List<AppCredential>> listCredentials(@PathVariable Long appId) {
        StpUtil.checkLogin();
        return ApiResponse.ok(UUID.randomUUID().toString(), appService.listCredentials(appId));
    }

    @PostMapping("/portal-api/v1/apps/{appId}/credentials")
    public ApiResponse<IssuedCredentialView> issueCredential(@PathVariable Long appId) {
        long userId = StpUtil.getLoginIdAsLong();
        return ApiResponse.ok(UUID.randomUUID().toString(), appService.issueCredential(appId, userId));
    }

    @PostMapping("/portal-api/v1/credentials/{credId}/revoke")
    public ApiResponse<Void> revokeCredential(@PathVariable Long credId) {
        StpUtil.checkLogin();
        appService.revokeCredential(credId);
        return ApiResponse.ok(UUID.randomUUID().toString(), null);
    }

    // --- Portal & Console Subscription APIs ---

    @PostMapping("/portal-api/v1/subscriptions")
    public ApiResponse<Subscription> applySubscription(@RequestBody ApplySubReq req) {
        long userId = StpUtil.getLoginIdAsLong();
        return ApiResponse.ok(UUID.randomUUID().toString(),
                subscriptionService.apply(req.getAppId(), req.getApiVersionId(), req.getApplyReason(),
                        req.getRequestedQps(), req.getRequestedDailyQuota(), userId));
    }

    @GetMapping("/console-api/v1/subscriptions")
    public ApiResponse<List<Subscription>> listSubscriptions(@RequestParam(required = false) String status) {
        StpUtil.checkLogin();
        return ApiResponse.ok(UUID.randomUUID().toString(), subscriptionService.listAll(status));
    }

    @PostMapping("/console-api/v1/subscriptions/{id}/approve")
    public ApiResponse<Subscription> approveSubscription(@PathVariable Long id, @RequestBody ApproveSubReq req) {
        long userId = StpUtil.getLoginIdAsLong();
        return ApiResponse.ok(UUID.randomUUID().toString(),
                subscriptionService.approve(id, req.getApprovedQps(), req.getApprovedDailyQuota(),
                        req.getApprovedMonthlyQuota(), req.getQuotaMode(), req.getComment(), userId));
    }

    @PostMapping("/console-api/v1/subscriptions/{id}/revoke")
    public ApiResponse<Subscription> revokeSubscription(@PathVariable Long id, @RequestParam(required = false) String comment) {
        long userId = StpUtil.getLoginIdAsLong();
        return ApiResponse.ok(UUID.randomUUID().toString(), subscriptionService.revoke(id, comment, userId));
    }

    // --- Console Governance Policy APIs ---

    @GetMapping("/console-api/v1/governance/rate-limits")
    public ApiResponse<List<RateLimitPolicy>> listRateLimits() {
        StpUtil.checkLogin();
        return ApiResponse.ok(UUID.randomUUID().toString(), governancePolicyService.listRateLimitPolicies());
    }

    @PutMapping("/console-api/v1/governance/rate-limits")
    public ApiResponse<RateLimitPolicy> upsertRateLimit(@RequestBody UpsertRateLimitReq req) {
        long userId = StpUtil.getLoginIdAsLong();
        return ApiResponse.ok(UUID.randomUUID().toString(),
                governancePolicyService.upsertRateLimit(req.getWorkspaceId(), req.getTargetType(), req.getTargetId(),
                        req.getQpsLimit(), req.getBurstCapacity(), req.isEnabled(), userId));
    }

    @GetMapping("/console-api/v1/governance/circuit-breakers")
    public ApiResponse<List<CircuitBreakerPolicy>> listCircuitBreakers() {
        StpUtil.checkLogin();
        return ApiResponse.ok(UUID.randomUUID().toString(), governancePolicyService.listCircuitBreakerPolicies());
    }

    @PutMapping("/console-api/v1/governance/circuit-breakers")
    public ApiResponse<CircuitBreakerPolicy> upsertCircuitBreaker(@RequestBody UpsertCircuitBreakerReq req) {
        long userId = StpUtil.getLoginIdAsLong();
        return ApiResponse.ok(UUID.randomUUID().toString(),
                governancePolicyService.upsertCircuitBreaker(
                        req.getWorkspaceId(), req.getTargetType(), req.getTargetId(),
                        req.getSlidingWindowType(), req.getSlidingWindowSize(), req.getMinimumNumberOfCalls(),
                        req.getFailureRateThreshold(), req.getSlowCallRateThreshold(), req.getSlowCallDurationMs(),
                        req.getWaitDurationInOpenMs(), req.getPermittedCallsInHalfOpen(),
                        req.getFallbackType(), req.getFallbackPayload(), req.isEnabled(), userId));
    }
}
