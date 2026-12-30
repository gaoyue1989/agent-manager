package main

import (
	"context"
	"fmt"
	"sort"
	"strings"
)

const (
	listPageSize  = 100
	listMaxPages  = 200
	listMaxSkills = 20000
)

type SkillSet struct {
	Skills []SkillDetail
	Total  int
	Pages  int
}

func discoverSkills(ctx context.Context, proxy ProxyClient, namespace string) (SkillSet, error) {
	expected := -1
	pages := 0
	seen := map[string]bool{}
	skills := []SkillDetail{}
	for pageNo := 1; pageNo <= listMaxPages; pageNo++ {
		page, err := proxy.List(ctx, namespace, pageNo, listPageSize)
		if err != nil {
			return SkillSet{}, fmt.Errorf("list page %d: %w", pageNo, err)
		}
		pages++
		if page.Total < 0 {
			return SkillSet{}, fmt.Errorf("%w: negative total=%d page=%d", ErrListIncomplete, page.Total, pageNo)
		}
		if expected < 0 {
			expected = page.Total
		} else if page.Total != expected {
			return SkillSet{}, fmt.Errorf("%w: total mismatch page=%d want=%d got=%d", ErrListIncomplete, pageNo, expected, page.Total)
		}
		if page.PageNo != pageNo {
			return SkillSet{}, fmt.Errorf("%w: pageNo echo=%d want=%d", ErrListIncomplete, page.PageNo, pageNo)
		}
		if page.PageSize <= 0 || len(page.Skills) > page.PageSize {
			return SkillSet{}, fmt.Errorf("%w: pageSize=%d skills=%d page=%d", ErrListIncomplete, page.PageSize, len(page.Skills), pageNo)
		}
		for _, item := range page.Skills {
			name := strings.TrimSpace(item.Name)
			if name == "" {
				return SkillSet{}, fmt.Errorf("%w: empty skill name page=%d", ErrListIncomplete, pageNo)
			}
			if seen[name] {
				return SkillSet{}, fmt.Errorf("%w: duplicate skill %q page=%d", ErrListIncomplete, name, pageNo)
			}
			seen[name] = true
			item.Name = name
			skills = append(skills, item)
			if len(skills) > listMaxSkills {
				return SkillSet{}, fmt.Errorf("%w: skill count exceeds %d", ErrListIncomplete, listMaxSkills)
			}
		}
		if len(skills) > expected {
			return SkillSet{}, fmt.Errorf("%w: collected=%d exceeds total=%d at page=%d", ErrListIncomplete, len(skills), expected, pageNo)
		}
		if len(skills) >= expected {
			break
		}
		if len(page.Skills) == 0 {
			return SkillSet{}, fmt.Errorf("%w: empty page=%d before total=%d collected=%d", ErrListIncomplete, pageNo, expected, len(skills))
		}
		if pageNo == listMaxPages {
			return SkillSet{}, fmt.Errorf("%w: page limit %d reached with %d of %d skills", ErrListIncomplete, listMaxPages, len(skills), expected)
		}
	}
	if expected < 0 || len(skills) < expected {
		return SkillSet{}, fmt.Errorf("%w: incomplete list collected=%d expected=%d", ErrListIncomplete, len(skills), expected)
	}
	sort.SliceStable(skills, func(i, j int) bool { return skills[i].Name < skills[j].Name })
	return SkillSet{Skills: skills, Total: expected, Pages: pages}, nil
}

type detailEntry struct {
	detail SkillDetail
	err    error
}

type detailCache struct {
	entries map[string]detailEntry
}

func newDetailCache() *detailCache {
	return &detailCache{entries: map[string]detailEntry{}}
}

func (c *detailCache) get(ctx context.Context, proxy ProxyClient, namespace, name string) (SkillDetail, error) {
	key := namespace + "|" + name
	if entry, ok := c.entries[key]; ok {
		return entry.detail, entry.err
	}
	detail, err := proxy.Detail(ctx, namespace, name)
	c.entries[key] = detailEntry{detail: detail, err: err}
	return detail, err
}
