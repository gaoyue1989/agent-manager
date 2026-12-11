package service

import (
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"testing"

	"agent-manager/backend/internal/store"
)

type hostPathTemplateSpec struct {
	Template struct {
		Spec struct {
			Volumes []struct {
				Name     string `json:"name"`
				HostPath *struct {
					Path string `json:"path"`
					Type string `json:"type"`
				} `json:"hostPath"`
			} `json:"volumes"`
			Containers []struct {
				Name         string      `json:"name"`
				Args         []string    `json:"args"`
				Env          []presetEnv `json:"env"`
				VolumeMounts []struct {
					Name      string `json:"name"`
					MountPath string `json:"mountPath"`
					ReadOnly  bool   `json:"readOnly"`
				} `json:"volumeMounts"`
			} `json:"containers"`
		} `json:"spec"`
	} `json:"template"`
}

func parseHostPathTemplate(t *testing.T, body string) hostPathTemplateSpec {
	t.Helper()
	var parsed hostPathTemplateSpec
	if err := json.Unmarshal([]byte(body), &parsed); err != nil {
		t.Fatalf("unmarshal pool template: %v", err)
	}
	return parsed
}

func TestSandboxProxyPoolHostPathMode(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
	})
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}

	_, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
		Name:         "oaf-demo-pool",
		CapacitySpec: capSpec,
		Skillsync:    &SandboxPoolSkillsync{Mode: "hostpath"},
	}, 0)
	if err != nil {
		t.Fatal(err)
	}

	parsed := parseHostPathTemplate(t, h.Reqs[0].Body)
	var foundVol bool
	for _, v := range parsed.Template.Spec.Volumes {
		if v.Name == skillsyncVolumeName && v.HostPath != nil {
			foundVol = true
			if v.HostPath.Path != "/var/lib/agent-skills/oaf-demo" || v.HostPath.Type != "DirectoryOrCreate" {
				t.Fatalf("hostPath volume mismatch: %+v", v.HostPath)
			}
		}
	}
	if !foundVol {
		t.Fatalf("missing skills-store hostPath volume: %+v", parsed.Template.Spec.Volumes)
	}

	main := parsed.Template.Spec.Containers[0]
	if len(main.Args) != 1 || strings.Contains(main.Args[0], sandboxPresetLauncherPath) {
		t.Fatalf("hostpath mode must not wrap launcher: %v", main.Args)
	}
	for _, e := range main.Env {
		if strings.HasPrefix(e.Name, "SKILLSYNC_") {
			t.Fatalf("hostpath mode must not inject SKILLSYNC_* env: %+v", main.Env)
		}
	}
	var foundMount bool
	for _, m := range main.VolumeMounts {
		if m.Name == skillsyncVolumeName {
			foundMount = true
			if m.MountPath != "/skills-store" || !m.ReadOnly {
				t.Fatalf("skills-store mount must be /skills-store readOnly=true: %+v", m)
			}
		}
	}
	if !foundMount {
		t.Fatalf("missing skills-store volumeMount: %+v", main.VolumeMounts)
	}
}

func TestSandboxProxyPoolHostPathCustomAndPlatformDefault(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	if err := core.DB.Save(&store.PlatformConfigEntity{EnvKey: "SKILLSYNC_MODE", Value: "hostpath"}).Error; err != nil {
		t.Fatal(err)
	}
	if err := core.DB.Save(&store.PlatformConfigEntity{EnvKey: "SKILLSYNC_HOST_ROOT", Value: "/data/skills"}).Error; err != nil {
		t.Fatal(err)
	}
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
	})
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}

	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
		Name:         "oaf-demo-pool",
		CapacitySpec: capSpec,
	}, 0); err != nil {
		t.Fatal(err)
	}
	parsed := parseHostPathTemplate(t, h.Reqs[0].Body)
	var gotHostPath string
	for _, v := range parsed.Template.Spec.Volumes {
		if v.Name == skillsyncVolumeName && v.HostPath != nil {
			gotHostPath = v.HostPath.Path
		}
	}
	if gotHostPath != "/data/skills/oaf-demo" {
		t.Fatalf("platform default hostPath = %q, want /data/skills/oaf-demo", gotHostPath)
	}

	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
		Name:         "oaf-demo-pool",
		CapacitySpec: capSpec,
		Skillsync:    &SandboxPoolSkillsync{Mode: "http"},
	}, 0); err != nil {
		t.Fatal(err)
	}
	parsedHTTP := parseHostPathTemplate(t, h.Reqs[1].Body)
	for _, v := range parsedHTTP.Template.Spec.Volumes {
		if v.Name == skillsyncVolumeName {
			t.Fatalf("explicit http override must not mount hostPath volume")
		}
	}
	if !strings.Contains(parsedHTTP.Template.Spec.Containers[0].Args[0], sandboxPresetLauncherPath) {
		t.Fatalf("explicit http override must use command wrapper: %v", parsedHTTP.Template.Spec.Containers[0].Args)
	}
}

func TestSandboxProxyPoolHostPathValidation(t *testing.T) {
	core, _, _, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}

	cases := []CreateSandboxPoolInput{
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "bogus"}},
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath", HostRoot: "relative/path"}},
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath", HostRoot: "/var/../etc"}},
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath", BaseURL: "http://x:8100"}},
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath", Interval: "30s"}},
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, DisableSyncd: true, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath"}},
	}
	for i, tc := range cases {
		if _, err := core.AdminCreateSandboxPool(tc, 0); !errors.Is(err, ErrInvalidForm) {
			t.Fatalf("case %d: err = %v, want ErrInvalidForm", i, err)
		}
	}
}

func TestSandboxProxyPoolPlatformDefaultHostPathValidation(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	if err := core.DB.Save(&store.PlatformConfigEntity{EnvKey: "SKILLSYNC_MODE", Value: "hostpath"}).Error; err != nil {
		t.Fatal(err)
	}
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
	})
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}

	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
		Name:         "oaf-demo-pool",
		CapacitySpec: capSpec,
		Skillsync:    &SandboxPoolSkillsync{BaseURL: "http://x:8100"},
	}, 0); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("platform default hostpath with baseUrl: err = %v, want ErrInvalidForm", err)
	}

	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
		Name:         "oaf-demo-pool",
		CapacitySpec: capSpec,
		ExtraEnv:     []SandboxPoolExtraEnv{{Name: "SKILLSYNC_INTERVAL", Value: "30s"}},
	}, 0); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("platform default hostpath with extraEnv: err = %v, want ErrInvalidForm", err)
	}

	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
		Name:         "oaf-demo-pool",
		CapacitySpec: capSpec,
		Skillsync:    &SandboxPoolSkillsync{StoreDir: "/custom-skills"},
	}, 0); err != nil {
		t.Fatalf("platform default hostpath with storeDir failed: %v", err)
	}
	parsed := parseHostPathTemplate(t, h.Reqs[0].Body)
	main := parsed.Template.Spec.Containers[0]
	for _, e := range main.Env {
		if strings.HasPrefix(e.Name, "SKILLSYNC_") {
			t.Fatalf("hostpath mode must not leak SKILLSYNC_* env: %+v", main.Env)
		}
	}
	var foundMount bool
	for _, m := range main.VolumeMounts {
		if m.Name == skillsyncVolumeName && m.MountPath == "/custom-skills" && m.ReadOnly {
			foundMount = true
		}
	}
	if !foundMount {
		t.Fatalf("expected custom storeDir mount /custom-skills RO, got %+v", main.VolumeMounts)
	}
}

func TestSandboxProxyPoolHostRootAndStoreDirSecurityValidation(t *testing.T) {
	core, _, _, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}

	bad := []CreateSandboxPoolInput{
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath", HostRoot: "/"}},
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath", HostRoot: "/etc"}},
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath", HostRoot: "/var/run/skills"}},
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath", StoreDir: "/opt/opensandbox"}},
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath", StoreDir: "/var/lib/sandbox/x"}},
		{Name: "oaf-demo-pool", CapacitySpec: capSpec, Skillsync: &SandboxPoolSkillsync{Mode: "hostpath", StoreDir: "/skills/../etc"}},
	}
	for i, tc := range bad {
		if _, err := core.AdminCreateSandboxPool(tc, 0); !errors.Is(err, ErrInvalidForm) {
			t.Fatalf("case %d: err = %v, want ErrInvalidForm", i, err)
		}
	}
}

func TestSandboxProxyPoolRecreatesWhenPlatformSkillsyncModeChanges(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	var deletes, creates, puts int
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		switch r.Method {
		case http.MethodPost:
			creates++
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
		case http.MethodDelete:
			deletes++
			w.WriteHeader(http.StatusNoContent)
		case http.MethodPut:
			puts++
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
		}
	})
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}
	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: capSpec}, 0); err != nil {
		t.Fatal(err)
	}
	if err := core.DB.Save(&store.PlatformConfigEntity{EnvKey: "SKILLSYNC_MODE", Value: "hostpath"}).Error; err != nil {
		t.Fatal(err)
	}
	if _, err := core.AdminUpdateSandboxPool("oaf-demo-pool", UpdateSandboxPoolInput{
		CapacitySpec: capSpec,
		Template:     &SandboxPoolTemplate{},
	}, 0); err != nil {
		t.Fatal(err)
	}
	if deletes != 1 || creates != 2 || puts != 0 {
		t.Fatalf("deletes=%d creates=%d puts=%d, want 1/2/0", deletes, creates, puts)
	}
}

func TestValidateSkillsyncStoreDirBlocksSystemPaths(t *testing.T) {
	for _, bad := range []string{"/etc", "/etc/ssl", "/usr/share", "/proc", "/sys", "/root", "/var/lib/kubelet"} {
		if err := validateSkillsyncStoreDir(bad); !errors.Is(err, ErrInvalidForm) {
			t.Fatalf("storeDir %q should be rejected, got %v", bad, err)
		}
	}
	if err := validateSkillsyncStoreDir("/skills-store"); err != nil {
		t.Fatalf("expected /skills-store valid, got %v", err)
	}
}

func TestPlatformDefaultEnvExcludesPlatformOnlyKeys(t *testing.T) {
	core, _, done := newTestCore(t)
	defer done()
	if _, err := core.UpdatePlatformConfig(map[string]string{
		"OPENSANDBOX_SERVER_URL":      "http://osb:8090",
		"SKILLSYNC_MODE":              "hostpath",
		"SKILLSYNC_HOST_ROOT":         "/var/lib/agent-skills",
		"SANDBOX_TASK_EXECUTOR_IMAGE": "reg.internal/task-executor:v1",
		"SANDBOX_EXECD_IMAGE":         "reg.internal/execd:v1",
	}); err != nil {
		t.Fatal(err)
	}
	on := true
	env := core.platformDefaultEnv(&AgentForm{Sandbox: &SandboxForm{Enabled: &on}})
	if env["OPENSANDBOX_SERVER_URL"] != "http://osb:8090" {
		t.Fatalf("expected OPENSANDBOX_SERVER_URL present, got %+v", env)
	}
	for _, k := range []string{"SKILLSYNC_MODE", "SKILLSYNC_HOST_ROOT", "SANDBOX_TASK_EXECUTOR_IMAGE", "SANDBOX_EXECD_IMAGE"} {
		if _, ok := env[k]; ok {
			t.Fatalf("platform-only key %q must not leak into service env", k)
		}
	}
}
