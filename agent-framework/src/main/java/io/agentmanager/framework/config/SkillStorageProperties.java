package io.agentmanager.framework.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "agent.skills.storage")
public record SkillStorageProperties(
    @DefaultValue("local") String type,
    @DefaultValue("/oaf-skills-staging") String stagingDir,
    @DefaultValue("") String packageVersion,
    @DefaultValue("") String s3Endpoint,
    @DefaultValue("") String s3AccessKey,
    @DefaultValue("") String s3SecretKey,
    @DefaultValue("agent-files") String s3Bucket,
    @DefaultValue("") String s3Prefix,
    @DefaultValue("5000") long syncIntervalMs,
    @DefaultValue("merge") String upgradePolicy,
    @DefaultValue("") String s3Region
) {
    @ConstructorBinding
    public SkillStorageProperties {
    }

    public SkillStorageProperties(
        String type, String stagingDir, String packageVersion,
        String s3Endpoint, String s3AccessKey, String s3SecretKey,
        String s3Bucket, String s3Prefix, long syncIntervalMs, String upgradePolicy
    ) {
        this(type, stagingDir, packageVersion, s3Endpoint, s3AccessKey, s3SecretKey,
            s3Bucket, s3Prefix, syncIntervalMs, upgradePolicy, "");
    }

    public boolean isS3() {
        return "s3".equalsIgnoreCase(type != null ? type.trim() : "");
    }

    public boolean isOverwritePolicy() {
        return "overwrite".equalsIgnoreCase(upgradePolicy != null ? upgradePolicy.trim() : "");
    }

    public String normalizedPrefix() {
        return normalizePrefix(s3Prefix);
    }

    public String normalizedRegion() {
        return s3Region == null ? "" : s3Region.trim();
    }

    public static String normalizePrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim().replace('\\', '/').replaceAll("/+", "/");
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    public String syncKey() {
        String bucket = s3Bucket != null ? s3Bucket.trim() : "";
        String prefix = normalizedPrefix();
        return prefix.isEmpty() ? bucket : bucket + "/" + prefix;
    }

    @Override
    public String toString() {
        return "SkillStorageProperties[type=" + type
            + ", stagingDir=" + stagingDir
            + ", packageVersion=" + packageVersion
            + ", s3Endpoint=" + s3Endpoint
            + ", s3AccessKey=" + (s3AccessKey == null || s3AccessKey.isBlank() ? "" : "***")
            + ", s3SecretKey=" + (s3SecretKey == null || s3SecretKey.isBlank() ? "" : "***")
            + ", s3Bucket=" + s3Bucket
            + ", s3Prefix=" + s3Prefix
            + ", s3Region=" + s3Region
            + ", syncIntervalMs=" + syncIntervalMs
            + ", upgradePolicy=" + upgradePolicy + "]";
    }
}
