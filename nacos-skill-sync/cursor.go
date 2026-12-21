package main

const (
	statePending         = "pending"
	stateApplied         = "applied"
	stateFailed          = "failed"
	stateUpstreamMissing = "upstream_missing"
	stateEvicted         = "evicted"
	stateSkippedNotS3    = "skipped_not_s3"
)

type cursorKey struct {
	Namespace string
	SkillName string
	Target    string
}

type cursorIndex map[cursorKey]Cursor

func newCursorIndex(rows []Cursor) cursorIndex {
	index := cursorIndex{}
	for _, row := range rows {
		index[cursorKey{Namespace: row.Namespace, SkillName: row.SkillName, Target: row.Target}] = row
	}
	return index
}

func (idx cursorIndex) get(key cursorKey) Cursor {
	return idx[key]
}

type cursorChanges struct {
	order []cursorKey
	rows  map[cursorKey]Cursor
}

func newCursorChanges() *cursorChanges {
	return &cursorChanges{order: []cursorKey{}, rows: map[cursorKey]Cursor{}}
}

func (c *cursorChanges) set(key cursorKey, row Cursor) {
	if _, exists := c.rows[key]; !exists {
		c.order = append(c.order, key)
	}
	c.rows[key] = row
}

func (c *cursorChanges) list() []Cursor {
	rows := make([]Cursor, 0, len(c.order))
	for _, key := range c.order {
		rows = append(rows, c.rows[key])
	}
	return rows
}

func (c *cursorChanges) len() int {
	return len(c.order)
}

type bindingClaims struct {
	claimed map[string]bool
}

func newBindingClaims() *bindingClaims {
	return &bindingClaims{claimed: map[string]bool{}}
}

func (b *bindingClaims) claim(namespace, skillName string) bool {
	key := namespace + "|" + skillName
	if b.claimed[key] {
		return false
	}
	b.claimed[key] = true
	return true
}

func countPending(index cursorIndex, changes *cursorChanges) int {
	states := map[cursorKey]string{}
	for key, row := range index {
		states[key] = row.State
	}
	for _, row := range changes.list() {
		states[cursorKey{Namespace: row.Namespace, SkillName: row.SkillName, Target: row.Target}] = row.State
	}
	pending := 0
	for _, state := range states {
		if state == statePending || state == stateFailed {
			pending++
		}
	}
	return pending
}
