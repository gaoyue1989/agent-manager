package handler

import (
	"net/http"

	"github.com/gin-gonic/gin"

	"agent-manager/backend/internal/service"
)

func registerSkillSync(g *gin.RouterGroup, core *service.Core) {
	sg := g.Group("/skill-sync")
	{
		sg.GET("/targets", func(c *gin.Context) {
			includeDisabled := false
			if raw := c.Query("includeDisabled"); raw != "" {
				if raw != "1" {
					Fail(c, http.StatusBadRequest, "includeDisabled only accepts 1")
					return
				}
				includeDisabled = true
			}
			out, err := core.SkillSyncTargets(includeDisabled)
			if err != nil {
				mapError(c, err)
				return
			}
			OK(c, out)
		})
		sg.GET("/cursor", func(c *gin.Context) {
			rows, err := core.SkillSyncCursors(service.SkillSyncCursorFilter{
				Namespace: c.Query("namespace"),
				Skill:     c.Query("skill"),
				State:     c.Query("state"),
			})
			if err != nil {
				mapError(c, err)
				return
			}
			OK(c, gin.H{"schemaVersion": 1, "rows": rows})
		})
		sg.PUT("/cursor", func(c *gin.Context) {
			var body struct {
				SchemaVersion int                            `json:"schemaVersion"`
				Rows          []service.SkillSyncCursorInput `json:"rows"`
			}
			if err := c.ShouldBindJSON(&body); err != nil {
				Fail(c, http.StatusBadRequest, err.Error())
				return
			}
			upserted, err := core.SkillSyncUpsertCursors(body.Rows)
			if err != nil {
				mapError(c, err)
				return
			}
			OK(c, gin.H{"upserted": upserted})
		})
		sg.PUT("/bindings", func(c *gin.Context) {
			var body service.SkillSyncBindingsInput
			if err := c.ShouldBindJSON(&body); err != nil {
				Fail(c, http.StatusBadRequest, err.Error())
				return
			}
			count, targets, err := core.SkillSyncPutBindings(body)
			if err != nil {
				mapError(c, err)
				return
			}
			OK(c, gin.H{"count": count, "targets": targets})
		})
		sg.GET("/bindings", func(c *gin.Context) {
			rows, err := core.SkillSyncBindings()
			if err != nil {
				mapError(c, err)
				return
			}
			OK(c, gin.H{"schemaVersion": 1, "bindings": rows})
		})
		sg.GET("/config", func(c *gin.Context) {
			view, err := core.SkillSyncConfig()
			if err != nil {
				mapError(c, err)
				return
			}
			OK(c, view)
		})
		sg.PUT("/config", func(c *gin.Context) {
			var body service.SkillSyncConfigInput
			if err := c.ShouldBindJSON(&body); err != nil {
				Fail(c, http.StatusBadRequest, err.Error())
				return
			}
			view, err := core.SkillSyncPutConfig(body, c.GetString("username"))
			if err != nil {
				mapError(c, err)
				return
			}
			OK(c, view)
		})
		sg.GET("/runtime", func(c *gin.Context) {
			view, err := core.SkillSyncRuntime()
			if err != nil {
				mapError(c, err)
				return
			}
			OK(c, view)
		})
	}
}
