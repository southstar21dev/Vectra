package migrations

import (
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	m "ganigeorgiev.com/pocketbase/pocketbase/migrations"
)

// Syllabus reading was removed before it was released. Dev databases still
// have the syllabus_rules cache it kept; this drops it. Elsewhere it never
// existed and there is nothing to do. Nothing to restore on the way down.
func init() {
	m.Register(func(app core.App) error {
		col, err := app.FindCollectionByNameOrId("syllabus_rules")
		if err != nil {
			return nil
		}
		return app.Delete(col)
	}, nil)
}
