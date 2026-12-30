// Package config 加载平台运行配置（全部来自环境变量，敏感项无默认值）。
package config

import (
	"errors"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"

	"k8s.io/apimachinery/pkg/util/validation"
)

// ImageOption 可选镜像项。
type ImageOption struct {
	Image string `json:"image"`
	Label string `json:"label"`
}

type Config struct {
	ServerPort int
	Namespace  string
	DataRoot   string // 共享 PVC 挂载点

	MySQLDSN string // 必填，无默认值

	AvailableImages []ImageOption
	DefaultImage    string

	// PlatformPVCName 业务 Pod 与后端共用的平台数据卷 PVC 名（OAF 包/文件落盘）。
	// 环境侧预先提供、平台不创建；空 = 默认 "platform-data"（历史行为）。
	// Helm 部署时指向环境已有 PVC（values.persistence.existingClaim）。
	PlatformPVCName string

	IngressClass string // 空 = 业务 Ingress 不写 ingressClassName（集群默认 IngressClass 兜底）
	IngressHost  string // 对外展示地址，如 172.20.0.2:30080
	IngressPort  int    // ingress http NodePort，仅用于拼接展示 URL
	// IngressHostSuffix 业务路由模式开关（subpath-routing-design §4.1，单一来源）：
	// 空 = router 模式——不构造 per-service Ingress，统一域名 /agent/{short} 子路径由
	// 集群内 platform-router（manifests/platform-router.yaml，nginx 原生 rewrite）承接，
	// 启动自检该 Service 必须存在（k8s.RequireRouter）；
	// 非空 = host 模式——host={K8sName}{suffix}、根路径直出（历史行为保留）。
	IngressHostSuffix string

	ResourceRequestsCPU string
	ResourceRequestsMem string
	ResourceLimitsCPU   string
	ResourceLimitsMem   string

	RegisterTimeout time.Duration // 等待 Deployment Ready 超时
	RegisterRetry   int           // agent-card 拉取重试次数

	DeploymentTemplate string // 业务 Deployment overlay 文件路径（Strategic Merge Patch），空=纯内置构造
	IngressTemplate    string // 业务 Ingress overlay 文件路径（Strategic Merge Patch），空=纯内置构造

	AuthToken string // 非空时启用 Bearer 校验（存量运维 API + MCP + admin 兼容通道）

	SkillSyncSecretKey string

	// JWTSecret 登录 token 签发/校验密钥（控制面拆分 M0；为空启动 fail-fast）
	JWTSecret string
	// AdminInitUser / AdminInitPassword 首个 admin 种子（仅 users 表为空时生效，幂等；
	// 两者任一为空则跳过并 warn——空库无 admin 时 console/admin 不可登录，属部署配置问题）
	AdminInitUser     string
	AdminInitPassword string

	PackageDownloadBase string // create_oaf_zip 返回 download_url 的基地址（集群内可达即可，代理方为业务 Agent Pod）

	// ---- 跨集群导出（设计 §5，契约 §2.3）----
	// ExportBaseImage 导出 OAF 配置镜像的基底镜像引用；缺省 busybox:1.36 指向 docker.io，
	// 离线/内网部署必须显式覆盖（契约 §9-D8：构建期 backend 运行环境须可达基底仓库）。
	ExportBaseImage string
	// ExportRegistryUsername / ExportRegistryPassword 直推目标仓库的推送凭证（可空=匿名）；
	// 经 backend 进程 env 注入（设计 §12.3），不进任何导出产物。
	ExportRegistryUsername string
	ExportRegistryPassword string

	// ---- 工具调用观测（tool-call-observability-design）----
	// Prometheus 查询入口（http://prometheus...:9090）；空 = 观测栈未部署，
	// observability 端点返回明确错误态，面板可读
	PrometheusURL string

	// ---- OpenViking 记忆供给（openviking-memory-integration-design §11.1）----
	// Enabled=false（默认）发布链路完全不感知 OpenViking；BaseURL/RootKey 任一为空即使
	// Enabled=true 也视为未配置（VikingAdmin 为 nil，行为等同关闭）
	OpenVikingEnabled        bool
	OpenVikingBaseURL        string
	OpenVikingRootKey        string
	SandboxImage             string
	SandboxTaskExecutorImage string
	SandboxExecdImage        string
}

func Load() (*Config, error) {
	c := &Config{
		ServerPort:      envInt("SERVER_PORT", 8080),
		Namespace:       envStr("NAMESPACE", "agent-platform"),
		DataRoot:        envStr("DATA_ROOT", "/data"),
		MySQLDSN:        envStr("MYSQL_DSN", ""),
		PlatformPVCName: envStr("PLATFORM_PVC_NAME", "platform-data"),
		// INGRESS_CLASS 缺省为空 = 业务 Ingress 不写 spec.ingressClassName，
		// 由 apiserver 落到集群默认 IngressClass（default-class 标注）；显式非空才固定
		IngressClass:        envStr("INGRESS_CLASS", ""),
		IngressHost:         envStr("INGRESS_HOST", "localhost"),
		IngressPort:         envInt("INGRESS_PORT", 30080),
		IngressHostSuffix:   envStr("INGRESS_HOST_SUFFIX", ""),
		ResourceRequestsCPU: envStr("RESOURCE_REQUESTS_CPU", "250m"),
		ResourceRequestsMem: envStr("RESOURCE_REQUESTS_MEM", "256Mi"),
		ResourceLimitsCPU:   envStr("RESOURCE_LIMITS_CPU", "1"),
		ResourceLimitsMem:   envStr("RESOURCE_LIMITS_MEM", "1Gi"),
		RegisterTimeout:     time.Duration(envInt("REGISTER_TIMEOUT_SEC", 120)) * time.Second,
		RegisterRetry:       envInt("REGISTER_RETRY", 5),
		DeploymentTemplate:  envStr("DEPLOYMENT_TEMPLATE", ""),
		IngressTemplate:     envStr("INGRESS_TEMPLATE", ""),
		AuthToken:           envStr("AUTH_TOKEN", ""),
		SkillSyncSecretKey:  envStr("SKILL_SYNC_SECRET_KEY", ""),
		JWTSecret:           envStr("JWT_SECRET", ""),
		AdminInitUser:       envStr("ADMIN_INIT_USER", ""),
		AdminInitPassword:   envStr("ADMIN_INIT_PASSWORD", ""),
		PackageDownloadBase: envStr("PACKAGE_DOWNLOAD_BASE", "http://platform-backend.agent-platform.svc.cluster.local:8080"),
		// 跨集群导出（设计 §5，契约 §2.3）：基底镜像与直推凭证；凭证可空=匿名推送
		ExportBaseImage:        envStr("EXPORT_BASE_IMAGE", "busybox:1.36"),
		ExportRegistryUsername: envStr("EXPORT_REGISTRY_USERNAME", ""),
		ExportRegistryPassword: envStr("EXPORT_REGISTRY_PASSWORD", ""),
		// OpenViking 记忆供给：root key 仅控制面持有（建/删 account、per-user key 签发）
		PrometheusURL:            envStr("PROMETHEUS_URL", ""),
		OpenVikingEnabled:        envStr("OPENVIKING_ENABLED", "") == "true",
		OpenVikingBaseURL:        envStr("OPENVIKING_BASE_URL", ""),
		OpenVikingRootKey:        envStr("OPENVIKING_ROOT_API_KEY", ""),
		SandboxImage:             envStr("SANDBOX_IMAGE", ""),
		SandboxTaskExecutorImage: envStr("SANDBOX_TASK_EXECUTOR_IMAGE", ""),
		SandboxExecdImage:        envStr("SANDBOX_EXECD_IMAGE", ""),
	}
	if c.MySQLDSN == "" {
		return nil, errors.New("MYSQL_DSN is required")
	}
	// JWT_SECRET 启动期校验（非请求期，M0 §2.1）：为空 fail-fast——登录态签发无密钥
	// 等于鉴权失效；部署清单/环境必须显式配置（manifests/platform.yaml 已带默认值占位）。
	if c.JWTSecret == "" {
		return nil, errors.New("JWT_SECRET is required (console login signing key)")
	}
	// 后缀格式非法时直接启动失败：域名形态一经生效会影响全部服务的 Ingress 与展示地址，
	// 与 MYSQL_DSN 缺失同策略（fail-fast），不在发布期逐个报错。
	if err := validateIngressHostSuffix(c.IngressHostSuffix); err != nil {
		return nil, err
	}
	// router 模式（suffix 空）没有 per-service Ingress，Ingress overlay 无处生效：
	// 残留的 path 模式模板必须在启动期暴露，而不是静默忽略（subpath-routing §4.1）。
	if c.IngressHostSuffix == "" && c.IngressTemplate != "" {
		return nil, errors.New("INGRESS_TEMPLATE is set but INGRESS_HOST_SUFFIX is empty (router mode): " +
			"router mode builds no per-service ingress, clear INGRESS_TEMPLATE or set a host suffix")
	}
	images, def, err := parseImages(envStr("AVAILABLE_IMAGES", ""), envStr("DEFAULT_IMAGE", ""))
	if err != nil {
		return nil, err
	}
	if len(images) == 0 {
		return nil, errors.New("AVAILABLE_IMAGES is required (e.g. 'agent-framework:latest|Agent Framework latest')")
	}
	if def == "" {
		def = images[0].Image
	}
	c.AvailableImages = images
	c.DefaultImage = def
	return c, nil
}

// INGRESS_HOST_SUFFIX 校验相关常量。K8sName 上界取 67（不是 63）：DeriveK8sName =
// Prefix + SanitizeK8sName(base)，而 SanitizeK8sName 内部先截断到 63 再前置 "oaf-"
// （internal/k8s/objects.go），叠加域名后仍须满足 DNS-1123 subdomain 上界 253。
const (
	maxK8sNameLen      = 67
	dnsMaxSubdomainLen = validation.DNS1123SubdomainMaxLength
)

// validateIngressHostSuffix 校验域名后缀：空值放行（path 模式）；非空时必须以 "." 开头、
// 去点后为合法 DNS-1123 subdomain 且逐段为合法 label（各段 ≤63），
// 且叠加最长 K8sName 后总长不超过 253（否则 apiserver 会拒收 Ingress）。
//
// 两道校验不可互相替代：IsDNS1123Subdomain 只做点分正则 + 整体 253 上界，其
// dns1123SubdomainFmt 正则不含每段长度约束（每段 ≤63 是 IsDNS1123Label 的职责），
// 只跑前者会让 64 字符的段直接放行。
//
// 拼接后的首段（{K8sName}{后缀第一段}）可能因 K8sName 最长 67 字符而超过 63：此处
// 不额外拒绝——K8s 对 rules[].host 只强校验 253 总量（issue §5 的不变量亦只写 253），
// 且平台本就在别处产出超 63 的对象名（{K8sName}-env-secret 等），按更严标准 fail-fast
// 只会拒掉 apiserver 接受、现实中可解析的配置。证书签发对首段长度的限制属环境侧责任。
func validateIngressHostSuffix(suffix string) error {
	if suffix == "" {
		return nil
	}
	if !strings.HasPrefix(suffix, ".") {
		return fmt.Errorf("INGRESS_HOST_SUFFIX must start with '.': %q", suffix)
	}
	trimmed := strings.TrimPrefix(suffix, ".")
	if errs := validation.IsDNS1123Subdomain(trimmed); len(errs) > 0 {
		return fmt.Errorf("invalid INGRESS_HOST_SUFFIX %q: %s", suffix, strings.Join(errs, "; "))
	}
	for _, seg := range strings.Split(trimmed, ".") {
		if errs := validation.IsDNS1123Label(seg); len(errs) > 0 {
			return fmt.Errorf("invalid INGRESS_HOST_SUFFIX %q: segment %q: %s",
				suffix, seg, strings.Join(errs, "; "))
		}
	}
	if len(suffix)+maxK8sNameLen > dnsMaxSubdomainLen {
		return fmt.Errorf("INGRESS_HOST_SUFFIX %q is too long: %d + %d > %d (host = k8sName + suffix must stay a valid DNS subdomain)",
			suffix, len(suffix), maxK8sNameLen, dnsMaxSubdomainLen)
	}
	return nil
}

// parseImages 解析 "img1|Label1,img2|Label2" 格式；DEFAULT_IMAGE 为空取第一项。
func parseImages(raw, def string) ([]ImageOption, string, error) {
	var out []ImageOption
	for _, part := range strings.Split(raw, ",") {
		part = strings.TrimSpace(part)
		if part == "" {
			continue
		}
		img, label := part, ""
		if i := strings.Index(part, "|"); i >= 0 {
			img, label = strings.TrimSpace(part[:i]), strings.TrimSpace(part[i+1:])
		}
		if img == "" {
			return nil, "", fmt.Errorf("invalid AVAILABLE_IMAGES entry: %q", part)
		}
		out = append(out, ImageOption{Image: img, Label: label})
	}
	for _, o := range out {
		if o.Image == def {
			return out, def, nil
		}
	}
	if len(out) > 0 && def == "" {
		return out, out[0].Image, nil
	}
	return out, def, nil
}

func envStr(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func envInt(k string, d int) int {
	if v := os.Getenv(k); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			return n
		}
	}
	return d
}

// IsAllowedImage 校验镜像是否在可选列表内。
func (c *Config) IsAllowedImage(img string) bool {
	for _, o := range c.AvailableImages {
		if o.Image == img {
			return true
		}
	}
	return false
}
