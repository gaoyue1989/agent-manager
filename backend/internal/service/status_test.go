package service

import (
	"testing"
	"time"
)

// 列表关键字过滤命中 displayName 与 k8s_name。
func TestListKeywordFilter(t *testing.T) {
	core, _, done := newTestCore(t)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	if _, err := core.Publish(PublishRequest{PackageID: pkg.ID, Name: "billing-bot"}); err != nil {
		t.Fatal(err)
	}

	byK8s, err := core.List("", "oaf-billing", 0, 0)
	if err != nil || len(byK8s) != 1 {
		t.Fatalf("filter by k8s_name: %v n=%d", err, len(byK8s))
	}
	byDisplay, err := core.List("", "billing-bot", 0, 0)
	if err != nil || len(byDisplay) != 1 {
		t.Fatalf("filter by display_name: %v n=%d", err, len(byDisplay))
	}
	none, err := core.List("", "no-such", 0, 0)
	if err != nil || len(none) != 0 {
		t.Fatalf("filter miss: %v n=%d", err, len(none))
	}
}

// 关键字含 LIKE 通配符必须按字面量匹配（escapeLike + ESCAPE '!' 查询路径）：
// 造 a_b/axb 两行——_ 转义失效时 pattern %a_b% 以单字符通配额外命中 axb（其 display_name
// 与 k8s_name oaf-axb 均含 a?b，命中数 1 vs 2 可判别）；% 转义失效时 pattern %%% 命中全部行。
func TestListKeywordLikeEscape(t *testing.T) {
	core, _, done := newTestCore(t)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	if _, err := core.Publish(PublishRequest{PackageID: pkg.ID, Name: "a_b"}); err != nil {
		t.Fatal(err)
	}
	pkg2 := uploadTestPkg(t, core, "2")
	if _, err := core.Publish(PublishRequest{PackageID: pkg2.ID, Name: "axb"}); err != nil {
		t.Fatal(err)
	}

	// _ 按字面量：恰命中 a_b 一行
	byUnderscore, err := core.List("", "a_b", 0, 0)
	if err != nil || len(byUnderscore) != 1 {
		t.Fatalf("keyword a_b: err=%v n=%d", err, len(byUnderscore))
	}
	if byUnderscore[0].DisplayName != "a_b" {
		t.Fatalf("keyword a_b matched %q", byUnderscore[0].DisplayName)
	}
	// 正向对照：普通关键字过滤本身可用（排除假阴性）
	byExact, err := core.List("", "axb", 0, 0)
	if err != nil || len(byExact) != 1 {
		t.Fatalf("keyword axb: err=%v n=%d", err, len(byExact))
	}
	// % 按字面量：不允许通配全部行
	byPercent, err := core.List("", "%", 0, 0)
	if err != nil || len(byPercent) != 0 {
		t.Fatalf("keyword %%: err=%v n=%d", err, len(byPercent))
	}
}

func TestListBulkPodsSingleK8sCall(t *testing.T) {
	core, fk, done := newTestCore(t)
	defer done()

	fk.CS().ClearActions()
	empty, err := core.List("", "", 0, 0)
	if err != nil || len(empty) != 0 {
		t.Fatalf("empty list: %v n=%d", err, len(empty))
	}
	for _, a := range fk.CS().Actions() {
		if a.GetVerb() == "list" && a.GetResource().Resource == "pods" {
			t.Fatalf("expected 0 pod list calls for empty service list, got action %+v", a)
		}
	}

	names := []string{"alpha-svc", "beta-svc", "gamma-svc"}
	for i, n := range names {
		suffix := ""
		if i > 0 {
			suffix = string(rune('1' + i))
		}
		pkg := uploadTestPkg(t, core, suffix)
		svc, err := core.Publish(PublishRequest{PackageID: pkg.ID, Name: n})
		if err != nil {
			t.Fatalf("publish %s: %v", n, err)
		}
		fk.MarkPodRunning(core.Cfg.Namespace, svc.K8sName+"-pod-0", svc.K8sName)
	}

	fk.CS().ClearActions()
	rows, err := core.List("", "", 0, 0)
	if err != nil {
		t.Fatalf("List: %v", err)
	}
	if len(rows) != len(names) {
		t.Fatalf("len=%d want %d", len(rows), len(names))
	}
	for _, r := range rows {
		if len(r.Pods) != 1 || r.Pods[0].Name != r.K8sName+"-pod-0" {
			t.Fatalf("service %s pods=%+v", r.K8sName, r.Pods)
		}
	}

	podListCalls := 0
	for _, a := range fk.CS().Actions() {
		if a.GetVerb() == "list" && a.GetResource().Resource == "pods" {
			podListCalls++
		}
	}
	if podListCalls != 1 {
		t.Fatalf("podListCalls=%d want 1", podListCalls)
	}
}

func TestListPage(t *testing.T) {
	core, fk, done := newTestCore(t)
	defer done()

	names := []string{"svc-a", "svc-b", "svc-c", "svc-d", "svc-e"}
	suffixes := []string{"", "a", "b", "c", "d"}
	for i, n := range names {
		pkg := uploadTestPkg(t, core, suffixes[i])
		svc, err := core.Publish(PublishRequest{PackageID: pkg.ID, Name: n})
		if err != nil {
			t.Fatalf("publish %s: %v", n, err)
		}
		fk.MarkPodRunning(core.Cfg.Namespace, svc.K8sName+"-pod-0", svc.K8sName)
	}

	fk.CS().ClearActions()
	p1, err := core.ListPage("", "", 0, 0, 1, 2)
	if err != nil {
		t.Fatalf("ListPage p1: %v", err)
	}
	if p1.Total != 5 || p1.Page != 1 || p1.PageSize != 2 || len(p1.Items) != 2 {
		t.Fatalf("unexpected p1: total=%d page=%d size=%d items=%d", p1.Total, p1.Page, p1.PageSize, len(p1.Items))
	}
	if p1.Items[0].DisplayName != "svc-e" || p1.Items[1].DisplayName != "svc-d" {
		t.Fatalf("unexpected order: %s, %s", p1.Items[0].DisplayName, p1.Items[1].DisplayName)
	}

	p3, err := core.ListPage("", "", 0, 0, 3, 2)
	if err != nil {
		t.Fatalf("ListPage p3: %v", err)
	}
	if p3.Total != 5 || len(p3.Items) != 1 || p3.Items[0].DisplayName != "svc-a" {
		t.Fatalf("unexpected p3: %+v", p3)
	}

	filtered, err := core.ListPage("", "svc-c", 0, 0, 0, 500)
	if err != nil {
		t.Fatalf("ListPage filtered: %v", err)
	}
	if filtered.Page != 1 || filtered.PageSize != maxListPageSize || filtered.Total != 1 || len(filtered.Items) != 1 {
		t.Fatalf("unexpected filtered: total=%d page=%d size=%d items=%d", filtered.Total, filtered.Page, filtered.PageSize, len(filtered.Items))
	}
}

// 纯中文 displayName 清洗后为空 → 回退通用名 oaf-svc，重名由 uniqName 加后缀解决。
func TestListChineseNameFallback(t *testing.T) {
	core, _, done := newTestCore(t)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc, err := core.Publish(PublishRequest{PackageID: pkg.ID, Name: "订单助手"})
	if err != nil {
		t.Fatal(err)
	}
	if svc.K8sName != "oaf-svc" {
		t.Fatalf("k8sName=%q want oaf-svc fallback", svc.K8sName)
	}
	// 第二个包换 slug 上传（同 slug+version 唯一索引，issue #172）；
	// 中文名同样清洗为空 → 回退名冲突，uniqName 加 -2 后缀
	pkg2 := uploadTestPkg(t, core, "2")
	svc2, err := core.Publish(PublishRequest{PackageID: pkg2.ID, Name: "工单机器人"})
	if err != nil {
		t.Fatal(err)
	}
	if svc2.K8sName != "oaf-svc-2" {
		t.Fatalf("k8sName=%q want oaf-svc-2", svc2.K8sName)
	}
}

func TestGetByK8sName(t *testing.T) {
	core, _, done := newTestCore(t)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	if _, err := core.Publish(PublishRequest{PackageID: pkg.ID}); err != nil {
		t.Fatal(err)
	}
	got, err := core.GetByK8sName("oaf-acme-demo")
	if err != nil || got.K8sName != "oaf-acme-demo" {
		t.Fatalf("GetByK8sName: %v %+v", err, got)
	}
	if _, err := core.GetByK8sName("no-such"); err != ErrNotFound {
		t.Fatalf("expect ErrNotFound, got %v", err)
	}
}

// backoff 曲线：2s 起步指数退避，第 5 次后封顶 32s。
func TestBackoffCurve(t *testing.T) {
	cases := map[int]time.Duration{
		1: 2 * time.Second,
		2: 4 * time.Second,
		3: 8 * time.Second,
		4: 16 * time.Second,
		5: 32 * time.Second,
		9: 32 * time.Second, // 封顶不再翻倍
	}
	for attempt, want := range cases {
		if got := backoff(attempt); got != want {
			t.Errorf("backoff(%d)=%v want %v", attempt, got, want)
		}
	}
}
