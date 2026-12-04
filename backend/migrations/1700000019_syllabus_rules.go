package migrations

import (
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	m "ganigeorgiev.com/pocketbase/pocketbase/migrations"
)

// syllabus_rules keeps what internal/syllabus read from a syllabus, under the
// document's SHA-256 (with the model and the course hint), so a course's
// syllabus is read once for everyone who sends it. Only the server writes or
// reads it: no API rules, so the records API is superuser-only. No user field
// and no document: the rules of a course are not personal data.
func init() {
	m.Register(func(app core.App) error {
		col := core.NewBaseCollection("syllabus_rules")
		col.Fields.Add(
			&core.TextField{Name: "key", Required: true, Max: 64},
			&core.TextField{Name: "model", Max: 100},
			&core.JSONField{Name: "rules", MaxSize: 64 << 10},
			&core.AutodateField{Name: "created", OnCreate: true},
		)
		col.AddIndex("idx_syllabus_rules_key", true, "key", "")
		return app.Save(col)
	}, func(app core.App) error {
		col, err := app.FindCollectionByNameOrId("syllabus_rules")
		if err != nil {
			return nil
		}
		return app.Delete(col)
	})
}
