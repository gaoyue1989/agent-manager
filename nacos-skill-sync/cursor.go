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
	Source    uint64
	Namespace string
	SkillName string
	Target    string
}

type cursorIndex map[cursorKey]Cursor

func newCursorIndex(rows []Cursor) cursorIndex {
	index := cursorIndex{}
	for _, row := range rows {
		if row.Source == 0 {
			row.Source = singleSourceID
		}
		index[cursorKey{Source: row.Source, Namespace: row.Namespace, SkillName: row.SkillName, Target: row.Target}] = row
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
	row.Source = key.Source
	row.Namespace = key.Namespace
	row.SkillName = key.SkillName
	row.Target = key.Target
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

type pendingTracker struct {
	states map[cursorKey]string
}

func newPendingTracker(index cursorIndex) *pendingTracker {
	states := make(map[cursorKey]string, len(index))
	for key, row := range index {
		states[key] = row.State
	}
	return &pendingTracker{states: states}
}

func (p *pendingTracker) set(key cursorKey, state string) {
	p.states[key] = state
}

func (p *pendingTracker) apply(changes *cursorChanges) {
	if changes == nil {
		return
	}
	for _, row := range changes.list() {
		source := row.Source
		if source == 0 {
			source = singleSourceID
		}
		p.states[cursorKey{Source: source, Namespace: row.Namespace, SkillName: row.SkillName, Target: row.Target}] = row.State
	}
}

func (p *pendingTracker) pending() int {
	count := 0
	for _, state := range p.states {
		if state == statePending || state == stateFailed {
			count++
		}
	}
	return count
}
