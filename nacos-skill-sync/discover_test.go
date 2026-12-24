package main

import (
	"context"
	"errors"
	"fmt"
	"testing"
)

func sortedNames(skills []SkillDetail) []string {
	out := make([]string, 0, len(skills))
	for _, item := range skills {
		out = append(out, item.Name)
	}
	return out
}

func TestDiscoverSkillsSinglePage(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{
		"public": {listItem("gamma", "1.0.0"), listItem("alpha", "1.0.0"), listItem("beta", "")},
	}}
	set, err := discoverSkills(context.Background(), proxy, "public")
	if err != nil {
		t.Fatalf("discover: %v", err)
	}
	if set.Total != 3 || set.Pages != 1 || len(set.Skills) != 3 {
		t.Fatalf("set = %+v, want 3 skills on 1 page", set)
	}
	names := sortedNames(set.Skills)
	if names[0] != "alpha" || names[1] != "beta" || names[2] != "gamma" {
		t.Fatalf("names = %v, want sorted alpha/beta/gamma", names)
	}
	if proxy.listCalls != 1 {
		t.Fatalf("listCalls = %d, want 1", proxy.listCalls)
	}
}

func TestDiscoverSkillsMultiPage(t *testing.T) {
	items := make([]SkillDetail, 0, 25)
	for i := 0; i < 25; i++ {
		items = append(items, listItem(fmt.Sprintf("skill-%02d", i), "1.0.0"))
	}
	proxy := &fakeProxyClient{
		lists:           map[string][]SkillDetail{"public": items},
		listPageSizeCap: 10,
	}
	set, err := discoverSkills(context.Background(), proxy, "public")
	if err != nil {
		t.Fatalf("discover: %v", err)
	}
	if set.Total != 25 || set.Pages != 3 || len(set.Skills) != 25 {
		t.Fatalf("set total=%d pages=%d skills=%d, want 25/3/25", set.Total, set.Pages, len(set.Skills))
	}
	if proxy.listCalls != 3 {
		t.Fatalf("listCalls = %d, want 3", proxy.listCalls)
	}
	names := sortedNames(set.Skills)
	for i := 0; i < 25; i++ {
		want := fmt.Sprintf("skill-%02d", i)
		if names[i] != want {
			t.Fatalf("names[%d] = %q, want %q", i, names[i], want)
		}
	}
}

func TestDiscoverSkillsEmptyTotalZero(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {}}}
	set, err := discoverSkills(context.Background(), proxy, "public")
	if err != nil {
		t.Fatalf("discover: %v", err)
	}
	if len(set.Skills) != 0 || set.Total != 0 || set.Pages != 1 {
		t.Fatalf("set = %+v, want empty set on 1 page", set)
	}
	if set.Skills == nil {
		t.Fatal("skills = nil, want empty slice")
	}
}

func TestDiscoverSkillsFailsOnTotalMismatch(t *testing.T) {
	proxy := &fakeProxyClient{listPages: map[string][]SkillListPage{
		"public": {
			{Total: 3, PageNo: 1, PageSize: 2, Skills: []SkillDetail{listItem("alpha", ""), listItem("beta", "")}},
			{Total: 4, PageNo: 2, PageSize: 2, Skills: []SkillDetail{listItem("gamma", "")}},
		},
	}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrListIncomplete) {
		t.Fatalf("err = %v, want ErrListIncomplete", err)
	}
}

func TestDiscoverSkillsFailsOnDuplicateName(t *testing.T) {
	proxy := &fakeProxyClient{listPages: map[string][]SkillListPage{
		"public": {
			{Total: 4, PageNo: 1, PageSize: 2, Skills: []SkillDetail{listItem("alpha", ""), listItem("beta", "")}},
			{Total: 4, PageNo: 2, PageSize: 2, Skills: []SkillDetail{listItem("alpha", ""), listItem("gamma", "")}},
		},
	}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrListIncomplete) {
		t.Fatalf("err = %v, want ErrListIncomplete", err)
	}
}

func TestDiscoverSkillsFailsOnTruncatedEmptyPage(t *testing.T) {
	proxy := &fakeProxyClient{listPages: map[string][]SkillListPage{
		"public": {
			{Total: 174, PageNo: 1, PageSize: 100, Skills: []SkillDetail{}},
		},
	}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrListIncomplete) {
		t.Fatalf("err = %v, want ErrListIncomplete", err)
	}
}

func TestDiscoverSkillsFailsOnPageNoEcho(t *testing.T) {
	proxy := &fakeProxyClient{listPages: map[string][]SkillListPage{
		"public": {
			{Total: 1, PageNo: 2, PageSize: 10, Skills: []SkillDetail{listItem("alpha", "")}},
		},
	}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrListIncomplete) {
		t.Fatalf("err = %v, want ErrListIncomplete", err)
	}
}

func TestDiscoverSkillsRejectsItemsBeyondZeroTotal(t *testing.T) {
	proxy := &fakeProxyClient{listPages: map[string][]SkillListPage{
		"public": {
			{Total: 0, PageNo: 1, PageSize: 10, Skills: []SkillDetail{listItem("alpha", "")}},
		},
	}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrListIncomplete) {
		t.Fatalf("err = %v, want ErrListIncomplete for items beyond zero total", err)
	}
}

func TestDiscoverSkillsRejectsCumulativeBeyondTotal(t *testing.T) {
	proxy := &fakeProxyClient{listPages: map[string][]SkillListPage{
		"public": {
			{Total: 3, PageNo: 1, PageSize: 2, Skills: []SkillDetail{listItem("alpha", ""), listItem("beta", "")}},
			{Total: 3, PageNo: 2, PageSize: 2, Skills: []SkillDetail{listItem("gamma", ""), listItem("delta", "")}},
		},
	}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrListIncomplete) {
		t.Fatalf("err = %v, want ErrListIncomplete for cumulative count beyond total", err)
	}
}

func TestDiscoverSkillsFailsOnPageSizeZero(t *testing.T) {
	proxy := &fakeProxyClient{listPages: map[string][]SkillListPage{
		"public": {
			{Total: 0, PageNo: 1, PageSize: 0, Skills: []SkillDetail{}},
		},
	}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrListIncomplete) {
		t.Fatalf("err = %v, want ErrListIncomplete", err)
	}
}

func TestDiscoverSkillsFailsOnEmptyName(t *testing.T) {
	proxy := &fakeProxyClient{listPages: map[string][]SkillListPage{
		"public": {
			{Total: 1, PageNo: 1, PageSize: 10, Skills: []SkillDetail{{Name: "  ", Enable: true}}},
		},
	}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrListIncomplete) {
		t.Fatalf("err = %v, want ErrListIncomplete", err)
	}
}

func TestDiscoverSkillsFailsOnMaxSkillsExceeded(t *testing.T) {
	items := make([]SkillDetail, 0, listMaxSkills+1)
	for i := 0; i <= listMaxSkills; i++ {
		items = append(items, listItem(fmt.Sprintf("skill-%05d", i), ""))
	}
	proxy := &fakeProxyClient{listPages: map[string][]SkillListPage{
		"public": {
			{Total: len(items), PageNo: 1, PageSize: len(items), Skills: items},
		},
	}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrListIncomplete) {
		t.Fatalf("err = %v, want ErrListIncomplete when skills exceed %d", err, listMaxSkills)
	}
}

func TestDiscoverSkillsPropagatesProxyAuth(t *testing.T) {
	proxy := &fakeProxyClient{listErrors: map[string]error{"public": ErrProxyAuth}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrProxyAuth) {
		t.Fatalf("err = %v, want ErrProxyAuth", err)
	}
	if proxy.listCalls != 1 {
		t.Fatalf("listCalls = %d, want 1 (no extra page)", proxy.listCalls)
	}
}

func TestDiscoverSkillsPropagatesProxyConfig(t *testing.T) {
	proxy := &fakeProxyClient{listErrors: map[string]error{"public": ErrProxyConfig}}
	_, err := discoverSkills(context.Background(), proxy, "public")
	if !errors.Is(err, ErrProxyConfig) {
		t.Fatalf("err = %v, want ErrProxyConfig", err)
	}
}

func TestDiscoverSkillsNamespaceIsolation(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{
		"public": {listItem("alpha", "1.0.0")},
		"team-b": {listItem("beta", "2.0.0")},
	}}
	set, err := discoverSkills(context.Background(), proxy, "team-b")
	if err != nil {
		t.Fatalf("discover: %v", err)
	}
	if len(set.Skills) != 1 || set.Skills[0].Name != "beta" {
		t.Fatalf("skills = %+v, want only team-b beta", set.Skills)
	}
}

func TestDetailCacheCallsProxyOncePerSkill(t *testing.T) {
	proxy := &fakeProxyClient{details: map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")}}
	cache := newDetailCache()
	first, err := cache.get(context.Background(), proxy, "public", "alpha")
	if err != nil || first.Name != "alpha" {
		t.Fatalf("first = %+v err = %v", first, err)
	}
	second, err := cache.get(context.Background(), proxy, "public", "alpha")
	if err != nil || second.Name != "alpha" {
		t.Fatalf("second = %+v err = %v", second, err)
	}
	if proxy.detailCalls != 1 {
		t.Fatalf("detailCalls = %d, want 1", proxy.detailCalls)
	}
	if _, err := cache.get(context.Background(), proxy, "team-b", "alpha"); !errors.Is(err, ErrUpstreamNotFound) {
		t.Fatalf("other namespace err = %v, want ErrUpstreamNotFound", err)
	}
	if proxy.detailCalls != 2 {
		t.Fatalf("detailCalls = %d, want 2 after other namespace lookup", proxy.detailCalls)
	}
}

func TestDetailCacheCachesErrors(t *testing.T) {
	proxy := &fakeProxyClient{detailErrors: map[string]error{"public|alpha": ErrProxyAuth}}
	cache := newDetailCache()
	for i := 0; i < 2; i++ {
		if _, err := cache.get(context.Background(), proxy, "public", "alpha"); !errors.Is(err, ErrProxyAuth) {
			t.Fatalf("attempt %d: err = %v, want ErrProxyAuth", i, err)
		}
	}
	if proxy.detailCalls != 1 {
		t.Fatalf("detailCalls = %d, want cached error", proxy.detailCalls)
	}
}
