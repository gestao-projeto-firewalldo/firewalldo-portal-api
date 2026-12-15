package com.firewalldo.portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.firewalldo.portal.MindMapAccess.Access;
import com.firewalldo.portal.MindMapAccess.Role;
import com.firewalldo.portal.SessionService.Actor;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/**
 * V1.2.07 — discussões por tópico do Mapa mental.
 * Ficam fora do desenho (não são regravadas por salvamentos nem voltam com a restauração de versões).
 * Excluir uma mensagem deixa um marcador "mensagem removida" para preservar o contexto.
 * Menções e respostas geram notificações internas para quem ainda tem acesso ao mapa.
 */
@RestController
@RequestMapping("/api/mind-maps/{id}/comments")
class MindMapCommentsController {
    private static final String THREADS = """
        SELECT COALESCE(jsonb_agg(jsonb_build_object('id',t.id,'topicId',t.topic_id,'topicTitle',t.topic_title,
          'resolvedAt',t.resolved_at,'resolvedByName',rb.name,'createdBy',t.created_by,'createdAt',t.created_at,'updatedAt',t.updated_at,
          'messages',(SELECT COALESCE(jsonb_agg(jsonb_build_object('id',c.id,'authorId',c.author_id,'authorName',a.name,
              'message',CASE WHEN c.removed_at IS NULL THEN c.message ELSE '' END,'mentions',to_jsonb(c.mentions),
              'createdAt',c.created_at,'editedAt',c.edited_at,'removedAt',c.removed_at) ORDER BY c.created_at,c.id),'[]'::jsonb)
            FROM mind_map_comments c LEFT JOIN members a ON a.id=c.author_id WHERE c.thread_id=t.id)) ORDER BY t.updated_at DESC),'[]'::jsonb)
        FROM mind_map_threads t LEFT JOIN members rb ON rb.id=t.resolved_by
        """;

    private final Store db;
    private final MindMapAccess access;
    private final MindMapEvents events;
    private final MindMapNotices maps;

    MindMapCommentsController(Store db, MindMapAccess access, MindMapEvents events, MindMapNotices maps) {
        this.db = db; this.access = access; this.events = events; this.maps = maps;
    }

    @GetMapping
    JsonNode list(@RequestAttribute Actor actor, @PathVariable String id) {
        UUID map = Input.id(id);
        access.view(actor, map);
        return db.require("Mapa não encontrado.", THREADS + " WHERE t.map_id=?", map);
    }

    /** Nova discussão em um tópico. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    JsonNode start(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID map = Input.id(id);
        Access a = access.comment(actor, map);
        var f = new Input(body);
        f.only("topicId", "topicTitle", "message", "mentions");
        String topic = f.key("topicId");
        if (topic.length() > 64) throw ApiError.invalid("Tópico inválido.");
        String title = f.optionalText("topicTitle", 2000);
        String message = f.text("message", 1, 5000);
        List<UUID> mentions = mentions(f, body);
        if (db.sql.queryForObject("SELECT count(*) FROM mind_map_threads WHERE map_id=?", Integer.class, map) >= 5000) throw ApiError.invalid("Limite de discussões do mapa atingido.");
        UUID thread = UUID.randomUUID();
        db.sql.update("INSERT INTO mind_map_threads(id,map_id,topic_id,topic_title,created_by) VALUES(?,?,?,?,?)", thread, map, topic, title.length() > 200 ? title.substring(0, 200) : title, actor.id());
        db.sql.update("INSERT INTO mind_map_comments(id,thread_id,author_id,message,mentions) VALUES(?,?,?,?,?::uuid[])", UUID.randomUUID(), thread, actor.id(), message, Store.array(mentions));
        notifyAll(actor, a, map, topic, title, mentions, List.of());
        events.publish(map, "comments", Map.of("threadId", thread.toString()));
        return list(actor, id);
    }

    @PostMapping("/{threadId}/replies")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    JsonNode reply(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String threadId, @RequestBody JsonNode body) {
        UUID map = Input.id(id);
        Access a = access.comment(actor, map);
        UUID thread = thread(map, Input.id(threadId));
        var f = new Input(body);
        f.only("message", "mentions");
        String message = f.text("message", 1, 5000);
        List<UUID> mentions = mentions(f, body);
        if (db.sql.queryForObject("SELECT count(*) FROM mind_map_comments WHERE thread_id=?", Integer.class, thread) >= 500) throw ApiError.invalid("Limite de respostas desta discussão atingido.");
        db.sql.update("INSERT INTO mind_map_comments(id,thread_id,author_id,message,mentions) VALUES(?,?,?,?,?::uuid[])", UUID.randomUUID(), thread, actor.id(), message, Store.array(mentions));
        db.sql.update("UPDATE mind_map_threads SET updated_at=clock_timestamp() WHERE id=?", thread);
        var info = db.sql.queryForMap("SELECT topic_id, topic_title FROM mind_map_threads WHERE id=?", thread);
        List<UUID> participants = db.sql.queryForList("SELECT DISTINCT author_id FROM mind_map_comments WHERE thread_id=? AND author_id IS NOT NULL", UUID.class, thread);
        notifyAll(actor, a, map, (String) info.get("topic_id"), (String) info.get("topic_title"), mentions, participants);
        events.publish(map, "comments", Map.of("threadId", thread.toString()));
        return list(actor, id);
    }

    /** Só o autor edita a própria mensagem. */
    @PatchMapping("/messages/{messageId}")
    @Transactional
    JsonNode edit(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String messageId, @RequestBody JsonNode body) {
        UUID map = Input.id(id);
        access.comment(actor, map);
        var row = message(map, Input.id(messageId));
        if (!actor.id().equals(row.get("author_id"))) throw ApiError.forbidden();
        if (row.get("removed_at") != null) throw ApiError.invalid("Mensagem removida.");
        var f = new Input(body);
        f.only("message");
        db.sql.update("UPDATE mind_map_comments SET message=?,edited_at=clock_timestamp() WHERE id=?", f.text("message", 1, 5000), Input.id(messageId));
        events.publish(map, "comments", Map.of());
        return list(actor, id);
    }

    /** O autor remove a própria mensagem; gestores do mapa e a administração moderam. */
    @DeleteMapping("/messages/{messageId}")
    @Transactional
    JsonNode remove(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String messageId) {
        UUID map = Input.id(id);
        Access a = access.view(actor, map);
        var row = message(map, Input.id(messageId));
        boolean own = actor.id().equals(row.get("author_id"));
        if (!own && !a.manage()) throw ApiError.forbidden();
        if (own && !a.comment()) throw ApiError.forbidden();
        db.sql.update("UPDATE mind_map_comments SET message='',removed_at=clock_timestamp(),removed_by=? WHERE id=? AND removed_at IS NULL", actor.id(), Input.id(messageId));
        events.publish(map, "comments", Map.of());
        return list(actor, id);
    }

    /** Resolver ou reabrir: quem abriu a discussão, editores, gestores e administração. */
    @PostMapping("/{threadId}/resolve")
    @Transactional
    JsonNode resolve(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String threadId, @RequestBody JsonNode body) {
        UUID map = Input.id(id);
        Access a = access.comment(actor, map);
        UUID thread = thread(map, Input.id(threadId));
        UUID creator = db.sql.queryForObject("SELECT created_by FROM mind_map_threads WHERE id=?", UUID.class, thread);
        if (!a.role().atLeast(Role.EDITOR) && !actor.id().equals(creator)) throw ApiError.forbidden();
        var f = new Input(body);
        f.only("resolved");
        if (f.bool("resolved")) db.sql.update("UPDATE mind_map_threads SET resolved_at=clock_timestamp(),resolved_by=?,updated_at=clock_timestamp() WHERE id=?", actor.id(), thread);
        else db.sql.update("UPDATE mind_map_threads SET resolved_at=NULL,resolved_by=NULL,updated_at=clock_timestamp() WHERE id=?", thread);
        events.publish(map, "comments", Map.of());
        return list(actor, id);
    }

    private UUID thread(UUID map, UUID thread) {
        Integer ok = db.sql.queryForObject("SELECT count(*) FROM mind_map_threads WHERE id=? AND map_id=?", Integer.class, thread, map);
        if (ok == null || ok == 0) throw ApiError.missing("Discussão não encontrada.");
        return thread;
    }

    private Map<String, Object> message(UUID map, UUID message) {
        var rows = db.sql.queryForList("""
            SELECT c.author_id, c.removed_at FROM mind_map_comments c JOIN mind_map_threads t ON t.id=c.thread_id
            WHERE c.id=? AND t.map_id=? FOR UPDATE OF c""", message, map);
        if (rows.isEmpty()) throw ApiError.missing("Mensagem não encontrada.");
        return rows.get(0);
    }

    private static List<UUID> mentions(Input f, JsonNode body) {
        if (!f.has("mentions")) return List.of();
        return Input.unique(Input.list(body.path("mentions"), 30, n -> {
            if (!n.isTextual()) throw ApiError.invalid("Menção inválida.");
            return Input.id(n.textValue());
        }));
    }

    /** Uma notificação por pessoa e por ação: menção tem prioridade sobre resposta. Só para quem ainda tem acesso. */
    private void notifyAll(Actor actor, Access a, UUID map, String topicId, String topicTitle, List<UUID> mentions, List<UUID> participants) {
        String actorName = db.sql.queryForObject("SELECT name FROM members WHERE id=?", String.class, actor.id());
        String mapName = db.sql.queryForObject("SELECT name FROM mind_maps WHERE id=?", String.class, map);
        String topic = topicTitle == null || topicTitle.isBlank() ? "um tópico" : "“" + (topicTitle.length() > 80 ? topicTitle.substring(0, 79) + "…" : topicTitle) + "”";
        String link = "/mapas-mentais/" + map + "#" + topicId;
        Set<UUID> done = new HashSet<>();
        done.add(actor.id());
        for (UUID m : mentions) {
            if (!done.add(m) || !access.stillAllowed(m, null, map)) continue;
            maps.notify(m, "Você foi mencionado em um mapa", actorName + " mencionou você em " + topic + " no mapa “" + mapName + "”.", link);
        }
        for (UUID m : participants) {
            if (!done.add(m) || !access.stillAllowed(m, null, map)) continue;
            maps.notify(m, "Nova resposta em um mapa", actorName + " respondeu à discussão em " + topic + " no mapa “" + mapName + "”.", link);
        }
    }
}
