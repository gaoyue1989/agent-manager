{{/* ---------- 基础命名与标签 ---------- */}}

{{/* fullname：生产侧对象名基底（契约 §6.2 ★ 必填，导出渲染恒写入；格式校验在 oaf-agent.validate） */}}
{{- define "oaf-agent.fullname" -}}
{{- required "fullnameOverride 必填（生产侧对象名基底，导出渲染恒写入；如 travel-agent）" .Values.fullnameOverride -}}
{{- end -}}

{{- define "oaf-agent.labels" -}}
app.kubernetes.io/name: {{ include "oaf-agent.fullname" . }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/instance: {{ .Release.Name }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" }}
{{- end -}}

{{- define "oaf-agent.selectorLabels" -}}
app.kubernetes.io/name: {{ include "oaf-agent.fullname" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{/* ---------- 镜像引用 ---------- */}}

{{/* agent-framework 基础镜像（业务运行时） */}}
{{- define "oaf-agent.imageBase" -}}
{{- required "image.base 必填（agent-framework 基础镜像完整引用）" .Values.image.base -}}
{{- end -}}

{{/* OAF 配置镜像（busybox 基底 + tar 层挂载点 /oaf/，initContainer 从中拷贝包内容） */}}
{{- define "oaf-agent.imageOaf" -}}
{{- required "image.oaf 必填（OAF 配置镜像完整引用）" .Values.image.oaf -}}
{{- end -}}

{{/* env/secretEnv 同键有效值：ConfigMap 值优先（对齐 envFrom「后引用者覆盖先引用者」，objects.go:179-182 同语义） */}}
{{- define "oaf-agent.envValue" -}}
{{- $key := index . "key" -}}
{{- or (index . "env" $key) (index . "secretEnv" $key) | default "" -}}
{{- end -}}

{{- define "oaf-agent.skillsStorageType" -}}
{{- $t := "local" -}}
{{- if .Values.skillsStorage -}}
{{- $t = (.Values.skillsStorage.type | default "local") | trim | lower -}}
{{- end -}}
{{- $t -}}
{{- end -}}

{{/* ---------- 渲染期校验（fail 早于装出 CrashLoop；先例 oaf-platform _helpers.tpl oaf.validate） ---------- */}}

{{- define "oaf-agent.validate" -}}
{{- $name := required "fullnameOverride 必填（生产侧对象名基底，导出渲染恒写入；如 travel-agent）" .Values.fullnameOverride -}}
{{- if not (regexMatch "^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$" $name) -}}
{{- fail (printf "fullnameOverride=%q 非法：须为 DNS-1123 兼容小写串（小写字母/数字/中划线/点号）" $name) -}}
{{- end -}}
{{/* Service 名 {fullname}-blocked 受 K8s 对象名 63 字符上限约束（-blocked 共 8 字符） */}}
{{- if gt (len $name) 55 -}}
{{- fail (printf "fullnameOverride=%s 超长：须 ≤55 字符（保证 %s-blocked ≤63）" $name $name) -}}
{{- end -}}
{{- if not .Values.image.base -}}
{{- fail "image.base 必填（agent-framework 基础镜像完整引用）" -}}
{{- end -}}
{{- if not .Values.image.oaf -}}
{{- fail "image.oaf 必填（OAF 配置镜像完整引用）" -}}
{{- end -}}
{{- if ne .Values.configInjection.mode "initContainer" -}}
{{- fail (printf "configInjection.mode=%q 非法：v1 仅支持 initContainer" .Values.configInjection.mode) -}}
{{- end -}}
{{/* env.AGENT_CONFIG_DIR 与挂载目录错位 = 必然 CrashLoop，渲染期直接拒绝 */}}
{{- $configDir := include "oaf-agent.envValue" (dict "key" "AGENT_CONFIG_DIR" "env" .Values.env "secretEnv" .Values.secretEnv) -}}
{{- if and $configDir (ne $configDir .Values.configInjection.dir) -}}
{{- fail (printf "env.AGENT_CONFIG_DIR=%s 与 configInjection.dir=%s 不一致：二者必须同值（/config 挂载即包内容目录）" $configDir .Values.configInjection.dir) -}}
{{- end -}}
{{- $skillsType := include "oaf-agent.skillsStorageType" . | trim -}}
{{- if and (ne $skillsType "local") (ne $skillsType "s3") -}}
{{- fail (printf "skillsStorage.type=%q 非法：仅支持 local 或 s3" $skillsType) -}}
{{- end -}}
{{- $envSkillType := include "oaf-agent.envValue" (dict "key" "SKILL_STORAGE_TYPE" "env" .Values.env "secretEnv" .Values.secretEnv) | trim | lower -}}
{{- if and (eq $envSkillType "s3") (ne $skillsType "s3") -}}
{{- fail "env.SKILL_STORAGE_TYPE=s3 时必须同时设置 skillsStorage.type=s3" -}}
{{- end -}}
{{- if and (eq $skillsType "s3") (ne $envSkillType "s3") -}}
{{- fail "skillsStorage.type=s3 时必须同时设置 env.SKILL_STORAGE_TYPE=s3" -}}
{{- end -}}
{{- if eq $skillsType "s3" -}}
{{- $stagingDir := "/oaf-skills-staging" -}}
{{- if and .Values.skillsStorage .Values.skillsStorage.stagingDir -}}
{{- $stagingDir = .Values.skillsStorage.stagingDir -}}
{{- end -}}
{{- $envStagingDir := include "oaf-agent.envValue" (dict "key" "SKILL_STAGING_DIR" "env" .Values.env "secretEnv" .Values.secretEnv) | trim -}}
{{- if and $envStagingDir (ne $envStagingDir $stagingDir) -}}
{{- fail (printf "env.SKILL_STAGING_DIR=%s 与 skillsStorage.stagingDir=%s 不一致" $envStagingDir $stagingDir) -}}
{{- end -}}
{{- $pkgVer := include "oaf-agent.envValue" (dict "key" "OAF_PACKAGE_VERSION" "env" .Values.env "secretEnv" .Values.secretEnv) | trim -}}
{{- if not $pkgVer -}}
{{- fail "skillsStorage.type=s3 时 env.OAF_PACKAGE_VERSION 必填" -}}
{{- end -}}
{{- $s3PrefixRaw := include "oaf-agent.envValue" (dict "key" "SKILL_STORAGE_S3_PREFIX" "env" .Values.env "secretEnv" .Values.secretEnv) | trim -}}
{{- $s3Prefix := $s3PrefixRaw | trimAll "/" -}}
{{- if not $s3Prefix -}}
{{- fail "skillsStorage.type=s3 时 env.SKILL_STORAGE_S3_PREFIX 必填" -}}
{{- end -}}
{{- if or (contains "//" $s3Prefix) (regexMatch "(^|/)\\.\\.?(/|$)" $s3Prefix) -}}
{{- fail (printf "env.SKILL_STORAGE_S3_PREFIX=%s 非法：禁止包含连续斜杠 '//' 或 '.' / '..' 路径段" $s3PrefixRaw) -}}
{{- end -}}
{{- end -}}
{{- $envFileType := include "oaf-agent.envValue" (dict "key" "FILE_STORAGE_TYPE" "env" .Values.env "secretEnv" .Values.secretEnv) | trim | lower -}}
{{- if eq $envFileType "s3" -}}
{{- $fileS3PrefixRaw := include "oaf-agent.envValue" (dict "key" "FILE_STORAGE_S3_PREFIX" "env" .Values.env "secretEnv" .Values.secretEnv) | trim -}}
{{- $fileS3Prefix := $fileS3PrefixRaw | trimAll "/" -}}
{{- if not $fileS3Prefix -}}
{{- fail "env.FILE_STORAGE_TYPE=s3 时 env.FILE_STORAGE_S3_PREFIX 必填" -}}
{{- end -}}
{{- if or (contains "//" $fileS3Prefix) (regexMatch "(^|/)\\.\\.?(/|$)" $fileS3Prefix) -}}
{{- fail (printf "env.FILE_STORAGE_S3_PREFIX=%s 非法：禁止包含连续斜杠 '//' 或 '.' / '..' 路径段" $fileS3PrefixRaw) -}}
{{- end -}}
{{- if eq $skillsType "s3" -}}
{{- $fileBucket := include "oaf-agent.envValue" (dict "key" "FILE_STORAGE_S3_BUCKET" "env" .Values.env "secretEnv" .Values.secretEnv) | trim | default "agent-files" -}}
{{- $skillBucket := include "oaf-agent.envValue" (dict "key" "SKILL_STORAGE_S3_BUCKET" "env" .Values.env "secretEnv" .Values.secretEnv) | trim | default $fileBucket -}}
{{- $skillS3Prefix := include "oaf-agent.envValue" (dict "key" "SKILL_STORAGE_S3_PREFIX" "env" .Values.env "secretEnv" .Values.secretEnv) | trim | trimAll "/" -}}
{{- if and (eq $fileBucket $skillBucket) (or (eq $fileS3Prefix $skillS3Prefix) (hasPrefix (printf "%s/" $fileS3Prefix) $skillS3Prefix) (hasPrefix (printf "%s/" $skillS3Prefix) $fileS3Prefix)) -}}
{{- fail (printf "FILE_STORAGE_S3_PREFIX=%s 与 SKILL_STORAGE_S3_PREFIX=%s 在同一桶 %s 内重叠或嵌套" $fileS3Prefix $skillS3Prefix $fileBucket) -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{/* 技能可改的两种形态二选一：S3 模式下 /config/skills 只是 S3 的本地缓存（业务 Pod 零 PVC），
     包目录再挂 PVC 会形成第二个技能事实源，渲染期拒绝 */}}
{{- if and (eq $skillsType "s3") .Values.persistence.existingClaim -}}
{{- fail "skillsStorage.type=s3 不能与 persistence.existingClaim 同开：S3 技能托管以 S3 为技能事实源、业务 Pod 不挂 PVC；要改用 PVC 请同时去掉 skillsStorage.type 与 env.SKILL_STORAGE_TYPE 的 s3 设置" -}}
{{- end -}}
{{- if lt (int .Values.replicas) 1 -}}
{{- fail (printf "replicas=%v 非法：须 ≥1（缺省 2，多副本横向扩展语义与单集群一致）" .Values.replicas) -}}
{{- end -}}
{{/* AGENT_WORKSPACE_DIR 缺省回落到包目录：非 S3 模式（含 PVC）主容器 /config 只读挂载，越界写入直接报 read-only；S3 模式可写 emptyDir，工作区缓存会污染 OAF 包——渲染期直接拒绝 */}}
{{- $workspaceDir := include "oaf-agent.envValue" (dict "key" "AGENT_WORKSPACE_DIR" "env" .Values.env "secretEnv" .Values.secretEnv) -}}
{{- if not $workspaceDir -}}
{{- fail "env.AGENT_WORKSPACE_DIR 必填（运行时可写工作目录，如 /workspace）" -}}
{{- end -}}
{{- if or (eq $workspaceDir .Values.configInjection.dir) (hasPrefix (printf "%s/" .Values.configInjection.dir) $workspaceDir) -}}
{{- fail (printf "env.AGENT_WORKSPACE_DIR=%s 不得位于包目录 %s 之下" $workspaceDir .Values.configInjection.dir) -}}
{{- end -}}
{{/* 路由校验（口径对齐 INGRESS_HOST_SUFFIX：host 模式后缀以 "." 开头、逐段合法 DNS label） */}}
{{- if .Values.ingress.enabled -}}
{{- if not .Values.ingress.hostSuffix -}}
{{- fail "ingress.enabled=true 时 ingress.hostSuffix 必填（以 \".\" 开头，如 .prod.example.cn；路由由外部 nginx 接管时改设 ingress.enabled=false）" -}}
{{- else if not (regexMatch "^\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$" .Values.ingress.hostSuffix) -}}
{{- fail (printf "ingress.hostSuffix=%q 非法：须以 \".\" 开头、去点后逐段为合法 DNS-1123 label（同 backend config.go 口径）" .Values.ingress.hostSuffix) -}}
{{- end -}}
{{- if and (eq (include "oaf-agent.tlsEnabled" . | trim) "true") (not (include "oaf-agent.tlsSecret" .)) -}}
{{- fail "ingress.tls.enabled=true 时 ingress.tls.secretName 必填（TLS 证书 Secret）" -}}
{{- end -}}
{{- end -}}
{{/* /config 与 /data/files 挂同一 PVC：两个 subPath 均必填、互不相同、互不嵌套——留空即挂 PVC 根，
     必然把另一目录套进来（上传目录落进包目录，或包内容经文件接口暴露） */}}
{{- if .Values.persistence.existingClaim -}}
{{- $configSub := trimAll "/" .Values.persistence.config.subPath -}}
{{- $filesSub := trimAll "/" .Values.persistence.files.subPath -}}
{{- if or (not $configSub) (not $filesSub) -}}
{{- fail "persistence.existingClaim 非空时 persistence.config.subPath 与 persistence.files.subPath 均必填：/config 与 /data/files 各占 PVC 内独占子路径，不挂 PVC 根" -}}
{{- end -}}
{{- if eq $configSub $filesSub -}}
{{- fail "persistence.config.subPath 与 persistence.files.subPath 不能相同：/config 与 /data/files 会挂到 PVC 同一目录" -}}
{{- end -}}
{{- if or (hasPrefix (printf "%s/" $configSub) $filesSub) (hasPrefix (printf "%s/" $filesSub) $configSub) -}}
{{- fail (printf "persistence.config.subPath=%q 与 persistence.files.subPath=%q 不得互相嵌套：上传目录会落入包目录（或包内容经文件接口暴露）" $configSub $filesSub) -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{/*
ingress TLS 开关归一：导出渲染按设计 §7.3 输出布尔 `tls: false`，同时兼容表形态
`tls: {enabled, secretName}`（chart 默认/手写 values），避免两种形状互斥导致导出产物不可直接部署。
*/}}
{{/* 缺键归一为空串：直接取 .Values.ingress.tls.enabled 遇缺键经 include 渲出 <no value> 占位符（非空串） */}}
{{- define "oaf-agent.tlsEnabled" -}}
{{- if kindIs "bool" .Values.ingress.tls -}}
{{- .Values.ingress.tls -}}
{{- else if .Values.ingress.tls -}}
{{- .Values.ingress.tls.enabled | default false -}}
{{- else -}}
false
{{- end -}}
{{- end -}}
{{/* 同上：表形态漏写 secretName 键时 <no value> 占位符会让 validate 的 not (include ...) 判非空失守，
  最终静默渲染 secretName: "" 的坏 Ingress（issue #291）；归一为空串使 validate 恢复 fail-fast */}}
{{- define "oaf-agent.tlsSecret" -}}
{{- if and .Values.ingress.tls (not (kindIs "bool" .Values.ingress.tls)) -}}
{{- index .Values.ingress.tls "secretName" | default "" -}}
{{- end -}}
{{- end -}}
