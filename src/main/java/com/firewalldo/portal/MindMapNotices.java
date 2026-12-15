package com.firewalldo.portal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** V1.2.07 — notificações internas e registros explícitos de auditoria do Mapa mental. */
@Component
class MindMapNotices {
    private final Store db;
    private final ObjectMapper json;
    MindMapNotices(Store db, ObjectMapper json) { this.db = db; this.json = json; }

    void notify(UUID member, String title, String description, String link) {
        db.sql.update("INSERT INTO notifications(id,member_id,kind,title,description,link) VALUES(?,?,'sistema',?,?,?)",
            UUID.randomUUID(), member, title, description.length() > 500 ? description.substring(0, 499) + "…" : description, link);
    }

    /** Exportação e importação, com o mesmo autor e IP que os gatilhos de auditoria usam. */
    void audit(String action, UUID map, String name, Map<String, ?> details) {
        String text;
        try { text = json.writeValueAsString(details); } catch (JsonProcessingException e) { text = "{}"; }
        db.sql.update("""
            INSERT INTO audit_logs(actor_id,actor_name,actor_email,action,entity,entity_id,target_name,ip,details)
            VALUES(NULLIF(current_setting('portal.actor_id',true),'')::uuid,COALESCE(NULLIF(current_setting('portal.actor_name',true),''),'Sistema'),
              COALESCE(current_setting('portal.actor_email',true),''),?,'mind_maps',?,?,NULLIF(current_setting('portal.ip',true),''),?::jsonb)""",
            action, map.toString(), name == null ? "" : name, text);
    }
}
