// 平台管理后端入口：REST(/api/v1) + MCP(/mcp，M3 接入) 同进程。
package main

import (
	"fmt"
	"log"
	"net/http"
	"os"
	"time"

	"github.com/gin-gonic/gin"

	"agent-manager/backend/config"
	"agent-manager/backend/internal/handler"
	"agent-manager/backend/internal/imagebuilder"
	k8sclient "agent-manager/backend/internal/k8s"
	"agent-manager/backend/internal/mcpsrv"
	"agent-manager/backend/internal/service"
	"agent-manager/backend/internal/store"
)

func main() {
	time.Local = time.UTC
	cfg, err := config.Load()
	if err != nil {
		log.Fatalf("config: %v", err)
	}
	db, err := store.Open(cfg.MySQLDSN)
	if err != nil {
		log.Fatalf("db: %v", err)
	}
	// 存量数据幂等回填（设计 §6.3）：仅平台自有表，二次启动零写入；先于路由装配
	if err := store.Backfill(db, cfg.AdminInitUser, cfg.AdminInitPassword); err != nil {
		log.Fatalf("migrate backfill: %v", err)
	}
	fs := &store.FS{Root: cfg.DataRoot}

	kc, err := k8sclient.NewInCluster(os.Getenv("KUBECONFIG"))
	if err != nil {
		log.Fatalf("k8s client: %v", err)
	}
	kc.WithNamespace(cfg.Namespace)

	// 业务 Deployment 构造门面：DEPLOYMENT_TEMPLATE 指向 overlay 文件（可空）。
	// 非法 overlay 启动即失败（fail-fast），避免带病受理发布请求。
	depBuilder, err := k8sclient.NewDeploymentBuilder(cfg.DeploymentTemplate)
	if err != nil {
		log.Fatalf("deployment template: %v", err)
	}

	// 业务 Ingress 构造门面：INGRESS_TEMPLATE 指向 overlay 文件（可空），
	// 语义同 DeploymentBuilder（SMP 合并 + 不变量校验 + 启动 fail-fast）。
	ingBuilder, err := k8sclient.NewIngressBuilder(cfg.IngressTemplate, cfg.IngressClass, cfg.IngressHostSuffix)
	if err != nil {
		log.Fatalf("ingress template: %v", err)
	}

	// router 模式启动自检（subpath-routing-design §4.1）：INGRESS_HOST_SUFFIX 空 =
	// 业务子路径流量经集群内 platform-router 路由，该 Service 缺失时发布照常成功但
	// /agent/* 全部不可达——与 INGRESS_TEMPLATE 探针同策略 fail-fast（CrashLoop 报错
	// 指向缺 manifest，而非静默放行）。
	if cfg.IngressHostSuffix == "" {
		if err := k8sclient.RequireRouter(kc, cfg.Namespace); err != nil {
			log.Fatalf("router mode: %v", err)
		}
	}

	core := service.NewCore(db, fs, kc, service.ConfigView{
		Namespace:                cfg.Namespace,
		PlatformPVCName:          cfg.PlatformPVCName,
		IngressClass:             cfg.IngressClass,
		IngressHost:              cfg.IngressHost,
		IngressPort:              cfg.IngressPort,
		IngressHostSuffix:        cfg.IngressHostSuffix,
		DefaultImage:             cfg.DefaultImage,
		ImageOptions:             toServiceImages(cfg.AvailableImages),
		ImageAllowed:             cfg.IsAllowedImage,
		ResCPU:                   cfg.ResourceRequestsCPU,
		ResMem:                   cfg.ResourceRequestsMem,
		LimCPU:                   cfg.ResourceLimitsCPU,
		LimMem:                   cfg.ResourceLimitsMem,
		RegisterTimeout:          cfg.RegisterTimeout,
		RegisterRetry:            cfg.RegisterRetry,
		DeployBuilder:            depBuilder,
		IngressBuilder:           ingBuilder,
		PackageDownloadBase:      cfg.PackageDownloadBase,
		PrometheusURL:            cfg.PrometheusURL,
		SandboxImage:             cfg.SandboxImage,
		SandboxTaskExecutorImage: cfg.SandboxTaskExecutorImage,
		SandboxExecdImage:        cfg.SandboxExecdImage,
	})
	// 身份与模型下发装配：introspect JWT 校验密钥 + running 后模型连接异步下发（M5）
	core.JWTSecret = cfg.JWTSecret
	if cfg.SkillSyncSecretKey != "" {
		core.SkillSyncSecretKey = cfg.SkillSyncSecretKey
	} else if cfg.AuthToken != "" {
		core.SkillSyncSecretKey = cfg.AuthToken
		log.Printf("[skill-sync] WARN SKILL_SYNC_SECRET_KEY is unset, falling back to AUTH_TOKEN to encrypt source passwords: rotating AUTH_TOKEN makes every stored source password undecryptable")
	} else {
		core.SkillSyncSecretKey = cfg.JWTSecret
		log.Printf("[skill-sync] WARN SKILL_SYNC_SECRET_KEY is unset, falling back to JWT_SECRET to encrypt source passwords: rotating JWT_SECRET makes every stored source password undecryptable")
	}
	core.OnServiceRunning = core.DeliverPendingForService
	// OpenViking 记忆供给（openviking-memory-integration-design §5/§11.1）：root key 仅
	// 控制面持有；总开关关闭或 BaseURL/RootKey 缺任一即 nil（平台未启用，发布链路零接触，
	// issue #414）
	core.Viking = service.NewVikingAdmin(cfg.OpenVikingEnabled, cfg.OpenVikingBaseURL, cfg.OpenVikingRootKey)
	// 跨集群导出装配（契约 §2.2）：OAF 配置镜像直推构建器（基底/凭证经 env 注入，
	// 设计 §12.3）；未配置 EXPORT_BASE_IMAGE 时 config.Load 已兜底 busybox:1.36
	core.Images = imagebuilder.NewRemoteBuilder(cfg.ExportBaseImage, cfg.ExportRegistryUsername, cfg.ExportRegistryPassword)

	gin.SetMode(gin.ReleaseMode)
	r := gin.New()
	r.Use(gin.Recovery())

	handler.Register(r, core, toHandlerImages(cfg.AvailableImages), cfg.AuthToken, cfg.JWTSecret)

	// M3：MCP streamableHttp /mcp 与 REST 同端口挂载
	// MCP 门面：streamableHttp /mcp 与 REST 同端口
	registerMCP(r, mcpsrv.New(core), cfg.AuthToken)

	log.Printf("platform-backend listening on :%d (ns=%s)", cfg.ServerPort, cfg.Namespace)
	if err := r.Run(fmt.Sprintf(":%d", cfg.ServerPort)); err != nil {
		log.Fatal(err)
	}
}

func registerMCP(r *gin.Engine, mcpHandler http.Handler, authToken string) {
	r.Any("/mcp", handler.Auth(authToken), gin.WrapH(mcpHandler))
}

func toHandlerImages(opts []config.ImageOption) []struct{ Image, Label string } {
	out := make([]struct{ Image, Label string }, 0, len(opts))
	for _, o := range opts {
		out = append(out, struct{ Image, Label string }{o.Image, o.Label})
	}
	return out
}

func toServiceImages(opts []config.ImageOption) []service.ImageOption {
	out := make([]service.ImageOption, 0, len(opts))
	for _, o := range opts {
		out = append(out, service.ImageOption{Image: o.Image, Label: o.Label})
	}
	return out
}
