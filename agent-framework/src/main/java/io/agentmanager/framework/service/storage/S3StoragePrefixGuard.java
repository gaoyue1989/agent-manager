package io.agentmanager.framework.service.storage;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.SkillStorageProperties;

@Component
public class S3StoragePrefixGuard {

    @Autowired
    public S3StoragePrefixGuard(AgentManagerProperties props, SkillStorageProperties skillProps) {
        validate(props != null ? props.file() : null, skillProps);
    }

    public static void validate(AgentManagerProperties.FileConfig file, SkillStorageProperties skill) {
        if (file == null || skill == null) {
            return;
        }
        boolean fileS3 = "s3".equalsIgnoreCase(file.storageType() != null ? file.storageType().trim() : "");
        if (!fileS3 || !skill.isS3()) {
            return;
        }
        String fileBucket = normalizeBucket(file.storageS3Bucket());
        String skillBucket = normalizeBucket(skill.s3Bucket());
        if (skillBucket.isEmpty()) {
            skillBucket = fileBucket;
        }
        if (fileBucket.isEmpty() || !fileBucket.equals(skillBucket)) {
            return;
        }
        String fileEndpoint = normalizeEndpoint(file.storageS3Endpoint());
        String skillEndpoint = normalizeEndpoint(skill.s3Endpoint());
        if (skillEndpoint.isEmpty()) {
            skillEndpoint = fileEndpoint;
        }
        if (!fileEndpoint.isEmpty() && !skillEndpoint.isEmpty() && !fileEndpoint.equalsIgnoreCase(skillEndpoint)) {
            return;
        }
        String filePrefix = file.normalizedStorageS3Prefix();
        String skillPrefix = skill.normalizedPrefix();
        validatePrefixSegments("FILE_STORAGE_S3_PREFIX", filePrefix);
        validatePrefixSegments("SKILL_STORAGE_S3_PREFIX", skillPrefix);
        if (filePrefix.isEmpty()) {
            if (skillPrefix.isEmpty()
                || prefixesOverlap("upload", skillPrefix)
                || prefixesOverlap("generated", skillPrefix)) {
                throw new IllegalStateException(
                    "S3 file and skill storage share bucket '" + fileBucket
                        + "' with overlapping prefixes: FILE_STORAGE_S3_PREFIX='' and SKILL_STORAGE_S3_PREFIX='"
                        + skillPrefix + "'");
            }
            return;
        }
        if (skillPrefix.isEmpty() || prefixesOverlap(filePrefix, skillPrefix)) {
            throw new IllegalStateException(
                "S3 file and skill storage share bucket '" + fileBucket
                    + "' with overlapping prefixes: FILE_STORAGE_S3_PREFIX='" + filePrefix
                    + "' and SKILL_STORAGE_S3_PREFIX='" + skillPrefix + "'");
        }
    }

    private static void validatePrefixSegments(String envName, String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return;
        }
        for (String seg : prefix.split("/")) {
            if (".".equals(seg) || "..".equals(seg)) {
                throw new IllegalStateException(
                    envName + " contains invalid path segment '" + seg + "': '" + prefix + "'");
            }
        }
    }

    static boolean prefixesOverlap(String a, String b) {
        if (a.equals(b)) {
            return true;
        }
        return a.startsWith(b + "/") || b.startsWith(a + "/");
    }

    private static String normalizeBucket(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String normalizeEndpoint(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
