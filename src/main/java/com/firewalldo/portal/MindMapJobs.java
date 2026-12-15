package com.firewalldo.portal;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * V1.2.07 — limpeza controlada do Mapa mental (uma vez por hora).
 * - Envios não concluídos há mais de 24 h são descartados (nunca aparecem como arquivo pronto).
 * - Instantâneos automáticos com mais de 90 dias saem do histórico (marcos nomeados ficam enquanto o mapa existir).
 * - Um arquivo só é apagado de verdade quando nenhum mapa, versão guardada ou cópia o usa há mais de 1 dia.
 */
@Component
class MindMapJobs {
    private final Store db;
    MindMapJobs(Store db) { this.db = db; }

    @Scheduled(initialDelayString = "${MINDMAP_JOBS_INITIAL_DELAY_MS:600000}", fixedDelayString = "${MINDMAP_JOBS_INTERVAL_MS:3600000}")
    @Transactional
    public void cleanup() {
        db.sql.update("""
            DELETE FROM mind_map_assets a USING mind_map_blobs b
            WHERE b.id=a.blob_id AND b.state='enviando' AND b.created_at < now()-interval '24 hours'""");
        db.sql.update("DELETE FROM mind_map_revisions WHERE kind IN ('auto','pre_restauracao') AND created_at < now()-interval '90 days'");
        db.sql.update("""
            DELETE FROM mind_map_assets a
            WHERE a.created_at < now()-interval '1 day'
              AND NOT EXISTS (SELECT 1 FROM mind_maps m WHERE m.id=a.map_id AND position(a.id::text IN m.content::text) > 0)
              AND NOT EXISTS (SELECT 1 FROM mind_map_revisions r WHERE r.map_id=a.map_id AND position(a.id::text IN r.content::text) > 0)""");
        db.sql.update("""
            DELETE FROM mind_map_blobs b
            WHERE NOT EXISTS (SELECT 1 FROM mind_map_assets a WHERE a.blob_id=b.id)
              AND (b.state='pronto' OR b.created_at < now()-interval '24 hours')""");
    }
}
