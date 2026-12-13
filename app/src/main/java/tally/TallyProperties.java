package tally;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** Every tunable in one place. Defaults are production-shaped; tests shrink the durations. */
@ConfigurationProperties("tally")
public class TallyProperties {
    /** Platform admin key. Only its SHA-256 hash is stored. */
    private String adminKey = "tk_admin_dev_only_change_me";
    private String apiVersion = "2026-12-01";

    // idempotency
    private Duration lockTimeout = Duration.ofSeconds(30);
    private Duration keyTtl = Duration.ofHours(24);

    // processor
    private String processorUrl = "http://127.0.0.1:4242";
    private Duration processorTimeout = Duration.ofSeconds(5);
    private Duration reconcileAfter = Duration.ofSeconds(30);

    // money
    private int feeBasisPoints = 290;
    private long feeFixed = 30;
    private long minimumAmount = 50;
    private Duration availabilityDelay = Duration.ofDays(2);
    private Duration payoutDelay = Duration.ofDays(1);
    /** Benchmark switch: lock and maintain running balances on hot platform accounts too. */
    private boolean lockPlatformAccounts = false;

    // webhooks
    private Duration webhookTimeout = Duration.ofSeconds(10);
    private Duration webhookBackoffBase = Duration.ofMinutes(1);
    private Duration webhookBackoffCap = Duration.ofHours(10);
    private int webhookMaxAttempts = 16;
    private Duration webhookDisableAfter = Duration.ofDays(3);
    private Duration webhookLease = Duration.ofSeconds(60);
    private Duration signatureTolerance = Duration.ofMinutes(5);
    private int dispatcherBatch = 64;
    private int dispatcherThreads = 16;
    /** Allow webhook URLs on loopback/private networks. Only for local development and tests. */
    private boolean webhookAllowPrivateHosts = false;

    // jobs
    private boolean jobsEnabled = true;
    private Duration jobInterval = Duration.ofSeconds(1);

    // rate limiting (requests/second per API key; 0 disables)
    private double rateLimitPerSecond = 0;
    private int rateLimitBurst = 100;

    // test-only crash injection (inert unless enabled)
    private boolean crashHooksEnabled = false;

    public String getAdminKey() { return adminKey; }
    public void setAdminKey(String v) { adminKey = v; }
    public String getApiVersion() { return apiVersion; }
    public void setApiVersion(String v) { apiVersion = v; }
    public Duration getLockTimeout() { return lockTimeout; }
    public void setLockTimeout(Duration v) { lockTimeout = v; }
    public Duration getKeyTtl() { return keyTtl; }
    public void setKeyTtl(Duration v) { keyTtl = v; }
    public String getProcessorUrl() { return processorUrl; }
    public void setProcessorUrl(String v) { processorUrl = v; }
    public Duration getProcessorTimeout() { return processorTimeout; }
    public void setProcessorTimeout(Duration v) { processorTimeout = v; }
    public Duration getReconcileAfter() { return reconcileAfter; }
    public void setReconcileAfter(Duration v) { reconcileAfter = v; }
    public int getFeeBasisPoints() { return feeBasisPoints; }
    public void setFeeBasisPoints(int v) { feeBasisPoints = v; }
    public long getFeeFixed() { return feeFixed; }
    public void setFeeFixed(long v) { feeFixed = v; }
    public long getMinimumAmount() { return minimumAmount; }
    public void setMinimumAmount(long v) { minimumAmount = v; }
    public Duration getAvailabilityDelay() { return availabilityDelay; }
    public void setAvailabilityDelay(Duration v) { availabilityDelay = v; }
    public Duration getPayoutDelay() { return payoutDelay; }
    public void setPayoutDelay(Duration v) { payoutDelay = v; }
    public boolean isLockPlatformAccounts() { return lockPlatformAccounts; }
    public void setLockPlatformAccounts(boolean v) { lockPlatformAccounts = v; }
    public Duration getWebhookTimeout() { return webhookTimeout; }
    public void setWebhookTimeout(Duration v) { webhookTimeout = v; }
    public Duration getWebhookBackoffBase() { return webhookBackoffBase; }
    public void setWebhookBackoffBase(Duration v) { webhookBackoffBase = v; }
    public Duration getWebhookBackoffCap() { return webhookBackoffCap; }
    public void setWebhookBackoffCap(Duration v) { webhookBackoffCap = v; }
    public int getWebhookMaxAttempts() { return webhookMaxAttempts; }
    public void setWebhookMaxAttempts(int v) { webhookMaxAttempts = v; }
    public Duration getWebhookDisableAfter() { return webhookDisableAfter; }
    public void setWebhookDisableAfter(Duration v) { webhookDisableAfter = v; }
    public Duration getWebhookLease() { return webhookLease; }
    public void setWebhookLease(Duration v) { webhookLease = v; }
    public Duration getSignatureTolerance() { return signatureTolerance; }
    public void setSignatureTolerance(Duration v) { signatureTolerance = v; }
    public int getDispatcherBatch() { return dispatcherBatch; }
    public void setDispatcherBatch(int v) { dispatcherBatch = v; }
    public int getDispatcherThreads() { return dispatcherThreads; }
    public void setDispatcherThreads(int v) { dispatcherThreads = v; }
    public boolean isWebhookAllowPrivateHosts() { return webhookAllowPrivateHosts; }
    public void setWebhookAllowPrivateHosts(boolean v) { webhookAllowPrivateHosts = v; }
    public boolean isJobsEnabled() { return jobsEnabled; }
    public void setJobsEnabled(boolean v) { jobsEnabled = v; }
    public Duration getJobInterval() { return jobInterval; }
    public void setJobInterval(Duration v) { jobInterval = v; }
    public double getRateLimitPerSecond() { return rateLimitPerSecond; }
    public void setRateLimitPerSecond(double v) { rateLimitPerSecond = v; }
    public int getRateLimitBurst() { return rateLimitBurst; }
    public void setRateLimitBurst(int v) { rateLimitBurst = v; }
    public boolean isCrashHooksEnabled() { return crashHooksEnabled; }
    public void setCrashHooksEnabled(boolean v) { crashHooksEnabled = v; }
}
