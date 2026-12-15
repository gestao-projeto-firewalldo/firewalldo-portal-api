package com.firewalldo.portal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.firewalldo.portal.MindMapAccess.Access;
import com.firewalldo.portal.SessionService.Actor;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * V1.2.07 — aba Mapa mental.
 * Cada mapa é um documento independente: nome, descrição, projeto opcional, proprietário, participantes, estado e o
 * desenho (tópicos, ramos e conexões) em JSON validado aqui, com revisão crescente: uma base desatualizada recebe 409
 * e nada é gravado (o portal concilia as mudanças e tenta de novo, sem apagar o trabalho de ninguém em silêncio).
 */
@RestController
@RequestMapping("/api/mind-maps")
class MindMapsController {
    static final int MAX_TOPICS = 5000;
    static final int MAX_EDGES = 10000;
    static final int MAX_CONTENT_CHARS = 8_000_000;
    static final double MAX_COORD = 1_000_000;
    static final String ID = "[A-Za-z0-9_-]{1,64}";
    static final String UUID_RE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final Set<String> CONTENT_KEYS = Set.of("schema", "theme", "topics", "edges");
    private static final Set<String> THEMES = Set.of("claro", "escuro", "papel", "contraste");
    private static final Set<String> TOPIC_KEYS = Set.of("id", "parentId", "center", "title", "rich", "note", "x", "y", "width",
        "order", "locked", "style", "branch", "icon", "label", "imageId", "imageWidth", "imageAlt", "files", "links");
    private static final Set<String> EDGE_KEYS = Set.of("id", "from", "to", "label", "labelPos", "style", "bend", "points", "fromSide", "toSide");
    private static final Set<String> SIDES = Set.of("auto", "top", "right", "bottom", "left");
    private static final Set<String> ROLES = Set.of("leitor", "comentarista", "editor", "gestor");

    /** Resumo para a biblioteca (sem o desenho completo). Parâmetros: membro atual ×3, admin, membro. */
    private static final String SUMMARY_FIELDS = """
        'id',m.id,'name',m.name,'description',m.description,'projectId',m.project_id,'projectName',p.name,
        'ownerId',m.owner_id,'ownerName',o.name,'state',m.state,'revision',m.revision,'topicCount',m.topic_count,
        'createdAt',m.created_at,'updatedAt',m.updated_at,'updatedByName',u.name,'trashedAt',m.trashed_at,
        'memberCount',(SELECT count(*) FROM mind_map_members x WHERE x.map_id=m.id),
        'favorite',EXISTS(SELECT 1 FROM mind_map_favorites f WHERE f.map_id=m.id AND f.member_id=?),
        'myRole',CASE WHEN ? THEN 'admin' WHEN m.owner_id=? THEN 'gestor' ELSE (SELECT role FROM mind_map_members x WHERE x.map_id=m.id AND x.member_id=?) END,
        'canExport',? OR m.owner_id=? OR COALESCE((SELECT can_export OR role='gestor' FROM mind_map_members x WHERE x.map_id=m.id AND x.member_id=?),false),
        'preview',(SELECT COALESCE(jsonb_agg(jsonb_build_object('id',s.t->>'id','p',s.t->>'parentId','x',s.t->'x','y',s.t->'y',
            'k',COALESCE(s.t->'center','false'::jsonb),'c',COALESCE(s.t->'branch'->>'color',s.t->'style'->>'fill'))),'[]'::jsonb)
          FROM (SELECT e AS t FROM jsonb_array_elements(m.content->'topics') AS e LIMIT 150) s)
        """;
    private static final String FROM = """
        FROM mind_maps m JOIN members o ON o.id=m.owner_id LEFT JOIN members u ON u.id=m.updated_by LEFT JOIN projects p ON p.id=m.project_id
        """;

    private final Store db;
    private final ObjectMapper json;
    private final MindMapAccess access;
    private final MindMapEvents events;
    private final MindMapNotices notices;

    MindMapsController(Store db, ObjectMapper json, MindMapAccess access, MindMapEvents events, MindMapNotices notices) {
        this.db = db; this.json = json; this.access = access; this.events = events; this.notices = notices;
    }

    private Object[] summaryArgs(Actor actor) {
        return new Object[] { actor.id(), actor.admin(), actor.id(), actor.id(), actor.admin(), actor.id(), actor.id() };
    }
    private static Object[] concat(Object[] a, Object... b) {
        Object[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    // ================================================================== biblioteca

    /** Mapas que o usuário pode acessar. q busca no nome, descrição e texto dos tópicos (e indica os tópicos encontrados). */
    @GetMapping
    List<JsonNode> list(@RequestAttribute Actor actor, @RequestParam(name = "q", required = false) String q) {
        String term = q == null ? "" : q.strip();
        if (term.length() > 200) throw ApiError.invalid("Busca muito longa.");
        String like = "%" + term.toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        String matches = term.isEmpty() ? "" : """
            ,'matches',(SELECT COALESCE(jsonb_agg(jsonb_build_object('id',z.t->>'id','title',z.t->>'title')),'[]'::jsonb)
              FROM (SELECT e AS t FROM jsonb_array_elements(m.content->'topics') AS e
                    WHERE lower(COALESCE(e->>'title','')||' '||COALESCE(e->>'note','')) LIKE ? LIMIT 3) z)
            """;
        Object[] args = summaryArgs(actor);
        if (!term.isEmpty()) args = concat(args, like);
        args = concat(args, actor.admin(), actor.id(), actor.id(), term, like);
        return db.list("SELECT jsonb_build_object(" + SUMMARY_FIELDS + matches + ") " + FROM + """
             WHERE (? OR m.owner_id=? OR EXISTS(SELECT 1 FROM mind_map_members x WHERE x.map_id=m.id AND x.member_id=?))
               AND (?='' OR lower(m.name||' '||m.description||' '||m.search_text) LIKE ?)
             ORDER BY m.updated_at DESC, m.id
            """, args);
    }

    @GetMapping("/{id}")
    JsonNode get(@RequestAttribute Actor actor, @PathVariable String id) {
        UUID uuid = Input.id(id);
        Access a = access.view(actor, uuid);
        return full(actor, a);
    }

    private JsonNode full(Actor actor, Access a) {
        ObjectNode out = (ObjectNode) db.require("Mapa não encontrado.",
            "SELECT jsonb_build_object(" + SUMMARY_FIELDS + ",'content',m.content) " + FROM + " WHERE m.id=?", concat(summaryArgs(actor), a.mapId()));
        out.put("myRole", a.role().label());
        out.put("canView", true);
        out.put("canComment", a.comment() && !"lixeira".equals(a.state()));
        out.put("canEdit", a.edit());
        out.put("canManage", a.manage());
        out.put("canExport", a.export());
        out.put("canDestroy", actor.general());
        return out;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    JsonNode create(@RequestAttribute Actor actor, @RequestBody JsonNode body) {
        var f = new Input(body);
        f.only("name", "description", "projectId", "content", "origin");
        String name = f.text("name", 1, 200);
        String description = f.optionalText("description", 5000);
        UUID project = project(f, body);
        String origin = f.has("origin") ? f.choice("origin", "vazio", "modelo", "importacao") : "vazio";
        Checked content = check(body.path("content"));
        if (!content.assets().isEmpty()) throw ApiError.invalid("Envie os arquivos depois de criar o mapa.");
        UUID id = UUID.randomUUID();
        db.sql.update("""
            INSERT INTO mind_maps(id,name,description,project_id,owner_id,content,topic_count,search_text,created_by,updated_by)
            VALUES(?,?,?,?,?,?::jsonb,?,?,?,?)""",
            id, name, description, project, actor.id(), content.json(), content.topics(), content.search(), actor.id(), actor.id());
        snapshot(id, 1, content, "auto", "", actor.id());
        if ("importacao".equals(origin)) notices.audit("importacao", id, name, Map.of("topics", content.topics()));
        return get(actor, id.toString());
    }

    /** Nome, descrição e projeto vinculado. Renomear o mapa não muda o tópico central. */
    @PatchMapping("/{id}")
    @Transactional
    JsonNode update(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID uuid = Input.id(id);
        Access a = access.manage(actor, uuid);
        if ("lixeira".equals(a.state())) throw ApiError.invalid("Mapa na lixeira: restaure para editar.");
        JsonNode current = lock(uuid);
        var f = new Input(body);
        f.only("name", "description", "projectId");
        String name = f.has("name") ? f.text("name", 1, 200) : current.path("name").asText();
        String description = f.has("description") ? f.text("description", 0, 5000) : current.path("description").asText();
        UUID project = f.has("projectId") ? project(f, body) : (current.path("projectId").isNull() ? null : Input.id(current.path("projectId").asText()));
        db.sql.update("UPDATE mind_maps SET name=?,description=?,project_id=?,updated_by=?,updated_at=clock_timestamp() WHERE id=?",
            name, description, project, actor.id(), uuid);
        events.publish(uuid, "meta", Map.of("name", name));
        return get(actor, id);
    }

    /** Salva o desenho. baseRevision diferente da atual devolve 409, sem gravar nada. */
    @PutMapping("/{id}/content")
    @Transactional
    JsonNode saveContent(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID uuid = Input.id(id);
        access.edit(actor, uuid);
        JsonNode current = lock(uuid);
        var f = new Input(body);
        f.only("baseRevision", "content");
        int base = f.number("baseRevision", 1, Integer.MAX_VALUE - 1);
        int revision = current.path("revision").asInt();
        if (base != revision) throw ApiError.conflict("O mapa foi alterado em outro lugar (revisão " + revision + ").");
        Checked content = check(body.path("content"));
        requireAssets(uuid, content.assets());
        db.sql.update("""
            UPDATE mind_maps SET content=?::jsonb,topic_count=?,search_text=?,revision=revision+1,updated_by=?,updated_at=clock_timestamp()
            WHERE id=? AND revision=?""",
            content.json(), content.topics(), content.search(), actor.id(), uuid, base);
        // Instantâneo no máximo a cada 5 minutos de atividade (além dos marcos e restaurações).
        Integer recent = db.sql.queryForObject("SELECT count(*) FROM mind_map_revisions WHERE map_id=? AND created_at>now()-interval '5 minutes'", Integer.class, uuid);
        if (recent != null && recent == 0) snapshot(uuid, revision + 1, content, "auto", "", actor.id());
        String name = db.sql.queryForObject("SELECT name FROM members WHERE id=?", String.class, actor.id());
        events.publish(uuid, "content", Map.of("revision", revision + 1, "by", actor.id().toString(), "byName", name == null ? "" : name));
        return db.require("Mapa não encontrado.",
            "SELECT jsonb_build_object('revision',revision,'updatedAt',updated_at,'topicCount',topic_count) FROM mind_maps WHERE id=?", uuid);
    }

    /** Cópia independente: novos identificadores de tópicos, conexões e arquivos; comentários, histórico e participantes não são herdados. */
    @PostMapping("/{id}/duplicate")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    JsonNode duplicate(@RequestAttribute Actor actor, @PathVariable String id) {
        UUID uuid = Input.id(id);
        Access a = access.view(actor, uuid);
        if ("lixeira".equals(a.state())) throw ApiError.invalid("Restaure o mapa antes de duplicar.");
        JsonNode source = full(actor, a);
        UUID copy = UUID.randomUUID();
        String base = source.path("name").asText();
        String name = (base.length() > 190 ? base.substring(0, 190) : base) + " — cópia";
        UUID project = source.path("projectId").isNull() ? null : Input.id(source.path("projectId").asText());
        // Insere primeiro com um desenho mínimo para poder copiar os arquivos para o novo mapa.
        ObjectNode remapped = (ObjectNode) remap(source.path("content"));
        db.sql.update("""
            INSERT INTO mind_maps(id,name,description,project_id,owner_id,content,topic_count,search_text,created_by,updated_by)
            VALUES(?,?,?,?,?,?::jsonb,1,'',?,?)""",
            copy, name, source.path("description").asText(), project, actor.id(), "{\"schema\":1,\"topics\":[],\"edges\":[]}", actor.id(), actor.id());
        Map<String, String> assetIds = new HashMap<>();
        for (JsonNode t : remapped.path("topics")) {
            for (String assetId : assetRefs(t)) {
                if (assetIds.containsKey(assetId)) continue;
                UUID fresh = UUID.randomUUID();
                int n = db.sql.update("""
                    INSERT INTO mind_map_assets(id,map_id,blob_id,name,kind,mime,size,created_by)
                    SELECT ?,?,blob_id,name,kind,mime,size,? FROM mind_map_assets WHERE id=? AND map_id=?""",
                    fresh, copy, actor.id(), UUID.fromString(assetId), uuid);
                if (n > 0) assetIds.put(assetId, fresh.toString());
            }
        }
        replaceAssets(remapped, assetIds);
        Checked content = check(remapped);
        db.sql.update("UPDATE mind_maps SET content=?::jsonb,topic_count=?,search_text=? WHERE id=?", content.json(), content.topics(), content.search(), copy);
        snapshot(copy, 1, content, "auto", "", actor.id());
        return get(actor, copy.toString());
    }

    @PostMapping("/{id}/archive")
    @Transactional
    JsonNode archive(@RequestAttribute Actor actor, @PathVariable String id) { return move(actor, id, "ativo", "arquivado"); }

    @PostMapping("/{id}/unarchive")
    @Transactional
    JsonNode unarchive(@RequestAttribute Actor actor, @PathVariable String id) { return move(actor, id, "arquivado", "ativo"); }

    /** Move para a lixeira (não apaga). */
    @DeleteMapping("/{id}")
    @Transactional
    JsonNode trash(@RequestAttribute Actor actor, @PathVariable String id) {
        UUID uuid = Input.id(id);
        Access a = access.manage(actor, uuid);
        lock(uuid);
        if ("lixeira".equals(a.state())) throw ApiError.invalid("O mapa já está na lixeira.");
        db.sql.update("UPDATE mind_maps SET state='lixeira',previous_state=?,trashed_at=clock_timestamp(),updated_by=?,updated_at=clock_timestamp() WHERE id=?",
            a.state(), actor.id(), uuid);
        events.publish(uuid, "state", Map.of("state", "lixeira"));
        return get(actor, id);
    }

    @PostMapping("/{id}/restore")
    @Transactional
    JsonNode restore(@RequestAttribute Actor actor, @PathVariable String id) {
        UUID uuid = Input.id(id);
        Access a = access.manage(actor, uuid);
        lock(uuid);
        if (!"lixeira".equals(a.state())) throw ApiError.invalid("O mapa não está na lixeira.");
        db.sql.update("UPDATE mind_maps SET state=COALESCE(previous_state,'ativo'),previous_state=NULL,trashed_at=NULL,updated_by=?,updated_at=clock_timestamp() WHERE id=?",
            actor.id(), uuid);
        events.publish(uuid, "state", Map.of("state", "restaurado"));
        return get(actor, id);
    }

    /** Exclusão definitiva: só administrador geral e só para mapas que já estão na lixeira. */
    @DeleteMapping("/{id}/permanent")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void destroy(@RequestAttribute Actor actor, @PathVariable String id) {
        if (!actor.general()) throw ApiError.forbidden();
        UUID uuid = Input.id(id);
        Access a = access.view(actor, uuid);
        lock(uuid);
        if (!"lixeira".equals(a.state())) throw ApiError.invalid("Mova o mapa para a lixeira antes de excluir definitivamente.");
        db.sql.update("DELETE FROM mind_maps WHERE id=?", uuid);
        events.publish(uuid, "revoked", Map.of("message", "Este mapa foi excluído."));
    }

    /** Favorito pessoal: não muda o mapa para os outros. */
    @PutMapping("/{id}/favorite")
    @Transactional
    JsonNode favorite(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID uuid = Input.id(id);
        access.view(actor, uuid);
        var f = new Input(body);
        f.only("favorite");
        if (f.bool("favorite")) db.sql.update("INSERT INTO mind_map_favorites(map_id,member_id) VALUES(?,?) ON CONFLICT DO NOTHING", uuid, actor.id());
        else db.sql.update("DELETE FROM mind_map_favorites WHERE map_id=? AND member_id=?", uuid, actor.id());
        return db.require("Mapa não encontrado.", "SELECT jsonb_build_object(" + SUMMARY_FIELDS + ") " + FROM + " WHERE m.id=?", concat(summaryArgs(actor), uuid));
    }

    // ================================================================== participantes

    @GetMapping("/{id}/members")
    JsonNode members(@RequestAttribute Actor actor, @PathVariable String id) {
        UUID uuid = Input.id(id);
        access.view(actor, uuid);
        return db.require("Mapa não encontrado.", """
            SELECT jsonb_build_object('owner',jsonb_build_object('memberId',o.id,'name',o.name,'email',o.email),
              'members',COALESCE((SELECT jsonb_agg(jsonb_build_object('memberId',a.id,'name',a.name,'email',a.email,'role',x.role,'canExport',x.can_export,'active',a.active) ORDER BY lower(a.name))
                FROM mind_map_members x JOIN members a ON a.id=x.member_id WHERE x.map_id=m.id),'[]'::jsonb))
            FROM mind_maps m JOIN members o ON o.id=m.owner_id WHERE m.id=?""", uuid);
    }

    /** Substitui a lista de participantes (o proprietário é sempre gestor e não entra na lista). */
    @PutMapping("/{id}/members")
    @Transactional
    JsonNode setMembers(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID uuid = Input.id(id);
        Access a = access.manage(actor, uuid);
        lock(uuid);
        new Input(body).only("members");
        JsonNode list = body.path("members");
        if (!list.isArray() || list.size() > 200) throw ApiError.invalid("Lista de participantes inválida.");
        Map<UUID, Object[]> wanted = new LinkedHashMap<>();
        for (JsonNode item : list) {
            var f = new Input(item);
            f.only("memberId", "role", "canExport");
            UUID member = Input.id(f.text("memberId", 36, 36));
            if (member.equals(a.ownerId())) continue;
            String role = f.choice("role", ROLES.toArray(String[]::new));
            boolean export = f.has("canExport") && f.bool("canExport");
            wanted.put(member, new Object[] { role, export });
        }
        if (!wanted.isEmpty()) {
            // Só usuários ativos entram (desativados que já estavam continuam preservados até a administração mudar).
            var existing = new HashSet<>(db.sql.queryForList("SELECT member_id FROM mind_map_members WHERE map_id=?", UUID.class, uuid));
            List<UUID> fresh = wanted.keySet().stream().filter(m -> !existing.contains(m)).toList();
            db.validateMembers(fresh);
        }
        var before = new HashSet<>(db.sql.queryForList("SELECT member_id FROM mind_map_members WHERE map_id=?", UUID.class, uuid));
        db.sql.update("DELETE FROM mind_map_members WHERE map_id=? AND NOT (member_id = ANY(?::uuid[]))", uuid, Store.array(new ArrayList<>(wanted.keySet())));
        String mapName = db.sql.queryForObject("SELECT name FROM mind_maps WHERE id=?", String.class, uuid);
        String actorName = db.sql.queryForObject("SELECT name FROM members WHERE id=?", String.class, actor.id());
        for (var e : wanted.entrySet()) {
            db.sql.update("""
                INSERT INTO mind_map_members(map_id,member_id,role,can_export) VALUES(?,?,?,?)
                ON CONFLICT(map_id,member_id) DO UPDATE SET role=EXCLUDED.role,can_export=EXCLUDED.can_export
                WHERE mind_map_members.role IS DISTINCT FROM EXCLUDED.role OR mind_map_members.can_export IS DISTINCT FROM EXCLUDED.can_export""",
                uuid, e.getKey(), e.getValue()[0], e.getValue()[1]);
            if (!before.contains(e.getKey()) && !e.getKey().equals(actor.id())) {
                notices.notify(e.getKey(), "Mapa compartilhado com você", actorName + " compartilhou o mapa “" + mapName + "” com você.", "/mapas-mentais/" + uuid);
            }
        }
        events.publish(uuid, "members", Map.of());
        events.revalidate(uuid);
        return members(actor, id);
    }

    /** Transfere a propriedade para outro usuário ativo; o proprietário anterior continua como gestor. */
    @PostMapping("/{id}/transfer")
    @Transactional
    JsonNode transfer(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID uuid = Input.id(id);
        Access a = access.manage(actor, uuid);
        lock(uuid);
        var f = new Input(body);
        f.only("ownerId");
        UUID owner = Input.id(f.text("ownerId", 36, 36));
        if (owner.equals(a.ownerId())) return members(actor, id);
        db.validateMembers(List.of(owner));
        db.sql.update("DELETE FROM mind_map_members WHERE map_id=? AND member_id=?", uuid, owner);
        db.sql.update("INSERT INTO mind_map_members(map_id,member_id,role,can_export) VALUES(?,?,'gestor',true) ON CONFLICT(map_id,member_id) DO UPDATE SET role='gestor'", uuid, a.ownerId());
        db.sql.update("UPDATE mind_maps SET owner_id=?,updated_by=?,updated_at=clock_timestamp() WHERE id=?", owner, actor.id(), uuid);
        String mapName = db.sql.queryForObject("SELECT name FROM mind_maps WHERE id=?", String.class, uuid);
        notices.notify(owner, "Você é o novo proprietário de um mapa", "Agora você é o proprietário do mapa “" + mapName + "”.", "/mapas-mentais/" + uuid);
        events.publish(uuid, "members", Map.of());
        return members(actor, id);
    }

    // ================================================================== visualização pessoal

    @GetMapping("/{id}/view")
    JsonNode view(@RequestAttribute Actor actor, @PathVariable String id) {
        UUID uuid = Input.id(id);
        access.view(actor, uuid);
        JsonNode v = db.first("SELECT view FROM mind_map_views WHERE map_id=? AND member_id=?", uuid, actor.id());
        return v == null ? json.createObjectNode() : v;
    }

    @PutMapping("/{id}/view")
    @Transactional
    JsonNode saveView(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID uuid = Input.id(id);
        access.view(actor, uuid);
        new Input(body).only("view");
        JsonNode v = body.path("view");
        if (!v.isObject()) throw ApiError.invalid("Visualização inválida.");
        String text = write(v);
        if (text.length() > 200_000) throw ApiError.invalid("Visualização muito grande.");
        db.sql.update("""
            INSERT INTO mind_map_views(map_id,member_id,view) VALUES(?,?,?::jsonb)
            ON CONFLICT(map_id,member_id) DO UPDATE SET view=EXCLUDED.view,updated_at=now()""", uuid, actor.id(), text);
        return v;
    }

    // ================================================================== modelos

    @GetMapping("/templates")
    List<JsonNode> templates() {
        return db.list("""
            SELECT jsonb_build_object('id',t.id,'name',t.name,'description',t.description,'createdBy',t.created_by,'createdByName',a.name,
              'createdAt',t.created_at,'topicCount',jsonb_array_length(t.content->'topics'),'content',t.content)
            FROM mind_map_templates t LEFT JOIN members a ON a.id=t.created_by ORDER BY lower(t.name),t.created_at""");
    }

    /** Salva o mapa como modelo, sem comentários, permissões nem arquivos (links são mantidos). */
    @PostMapping("/{id}/template")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    JsonNode saveTemplate(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID uuid = Input.id(id);
        Access a = access.manage(actor, uuid);
        var f = new Input(body);
        f.only("name", "description");
        String name = f.text("name", 1, 200);
        String description = f.optionalText("description", 5000);
        if (db.sql.queryForObject("SELECT count(*) FROM mind_map_templates", Integer.class) >= 200) throw ApiError.invalid("Limite de 200 modelos.");
        ObjectNode content = (ObjectNode) full(actor, a).path("content").deepCopy();
        for (JsonNode t : content.path("topics")) ((ObjectNode) t).remove(List.of("imageId", "imageWidth", "imageAlt", "files"));
        Checked checked = check(remap(content));
        UUID tid = UUID.randomUUID();
        db.sql.update("INSERT INTO mind_map_templates(id,name,description,content,created_by) VALUES(?,?,?,?::jsonb,?)", tid, name, description, checked.json(), actor.id());
        return db.require("Modelo não encontrado.", "SELECT jsonb_build_object('id',id,'name',name) FROM mind_map_templates WHERE id=?", tid);
    }

    @DeleteMapping("/templates/{tid}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void deleteTemplate(@RequestAttribute Actor actor, @PathVariable String tid) {
        UUID uuid = Input.id(tid);
        var owner = db.sql.queryForList("SELECT created_by FROM mind_map_templates WHERE id=?", UUID.class, uuid);
        if (owner.isEmpty()) throw ApiError.missing("Modelo não encontrado.");
        if (!actor.admin() && !actor.id().equals(owner.get(0))) throw ApiError.forbidden();
        db.sql.update("DELETE FROM mind_map_templates WHERE id=?", uuid);
    }

    // ================================================================== histórico

    @GetMapping("/{id}/revisions")
    List<JsonNode> revisions(@RequestAttribute Actor actor, @PathVariable String id) {
        UUID uuid = Input.id(id);
        access.view(actor, uuid);
        return db.list("""
            SELECT jsonb_build_object('id',r.id,'revision',r.revision,'kind',r.kind,'label',r.label,'authorName',a.name,
              'createdAt',r.created_at,'topicCount',r.topic_count)
            FROM mind_map_revisions r LEFT JOIN members a ON a.id=r.author_id
            WHERE r.map_id=? ORDER BY r.created_at DESC, r.revision DESC LIMIT 300""", uuid);
    }

    @GetMapping("/{id}/revisions/{rid}")
    JsonNode revision(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String rid) {
        UUID uuid = Input.id(id);
        access.view(actor, uuid);
        return db.require("Versão não encontrada.", """
            SELECT jsonb_build_object('id',r.id,'revision',r.revision,'kind',r.kind,'label',r.label,'authorName',a.name,'createdAt',r.created_at,'content',r.content)
            FROM mind_map_revisions r LEFT JOIN members a ON a.id=r.author_id WHERE r.map_id=? AND r.id=?""", uuid, Input.id(rid));
    }

    /** Marco nomeado do estado salvo atual. */
    @PostMapping("/{id}/revisions")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    JsonNode milestone(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID uuid = Input.id(id);
        access.edit(actor, uuid);
        var f = new Input(body);
        f.only("label");
        String label = f.text("label", 1, 200);
        JsonNode current = lock(uuid);
        JsonNode content = db.require("Mapa não encontrado.", "SELECT content FROM mind_maps WHERE id=?", uuid);
        Checked checked = check(content);
        UUID rid = snapshot(uuid, current.path("revision").asInt(), checked, "marco", label, actor.id());
        events.publish(uuid, "revisions", Map.of());
        return db.require("Versão não encontrada.", "SELECT jsonb_build_object('id',id,'revision',revision,'label',label) FROM mind_map_revisions WHERE id=?", rid);
    }

    /**
     * Restaura uma versão: cria antes um ponto de recuperação do estado atual e grava a versão escolhida como nova revisão.
     * Comentários, participantes e auditoria não voltam no tempo.
     */
    @PostMapping("/{id}/revisions/{rid}/restore")
    @Transactional
    JsonNode restoreRevision(@RequestAttribute Actor actor, @PathVariable String id, @PathVariable String rid) {
        UUID uuid = Input.id(id);
        Access a = access.manage(actor, uuid);
        if (!"ativo".equals(a.state())) throw ApiError.invalid("Só mapas ativos podem ter versões restauradas.");
        JsonNode current = lock(uuid);
        int revision = current.path("revision").asInt();
        JsonNode target = db.require("Versão não encontrada.", "SELECT jsonb_build_object('revision',revision,'content',content) FROM mind_map_revisions WHERE map_id=? AND id=?", uuid, Input.id(rid));
        JsonNode now = db.require("Mapa não encontrado.", "SELECT content FROM mind_maps WHERE id=?", uuid);
        snapshot(uuid, revision, check(now), "pre_restauracao", "Antes de restaurar a revisão " + target.path("revision").asInt(), actor.id());
        Checked restored = check(target.path("content"));
        requireAssets(uuid, restored.assets());
        db.sql.update("UPDATE mind_maps SET content=?::jsonb,topic_count=?,search_text=?,revision=revision+1,updated_by=?,updated_at=clock_timestamp() WHERE id=?",
            restored.json(), restored.topics(), restored.search(), actor.id(), uuid);
        snapshot(uuid, revision + 1, restored, "restauracao", "Restaurado da revisão " + target.path("revision").asInt(), actor.id());
        String name = db.sql.queryForObject("SELECT name FROM members WHERE id=?", String.class, actor.id());
        events.publish(uuid, "content", Map.of("revision", revision + 1, "by", actor.id().toString(), "byName", name == null ? "" : name, "restored", true));
        return get(actor, id);
    }

    // ================================================================== exportação e eventos

    /** Registra uma exportação feita no portal (o arquivo é montado no navegador com o que o usuário já pode ver). */
    @PostMapping("/{id}/exports")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void exported(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID uuid = Input.id(id);
        Access a = access.view(actor, uuid);
        if (!a.export()) throw ApiError.forbidden();
        var f = new Input(body);
        f.only("format", "scope");
        String format = f.choice("format", "png", "svg", "pdf", "markdown", "zip");
        String scope = f.has("scope") ? f.choice("scope", "mapa", "ramo") : "mapa";
        String name = db.sql.queryForObject("SELECT name FROM mind_maps WHERE id=?", String.class, uuid);
        notices.audit("exportacao", uuid, name, Map.of("format", format, "scope", scope));
    }

    /** Eventos em tempo real. "no-transform" evita que o proxy do portal comprima e segure os eventos. */
    @GetMapping(path = "/{id}/events", produces = "text/event-stream")
    ResponseEntity<SseEmitter> events(@RequestAttribute Actor actor, @PathVariable String id) {
        UUID uuid = Input.id(id);
        access.view(actor, uuid);
        String name = db.sql.queryForObject("SELECT name FROM members WHERE id=?", String.class, actor.id());
        return ResponseEntity.ok()
            .header("Cache-Control", "no-cache, no-transform")
            .header("X-Accel-Buffering", "no")
            .body(events.subscribe(uuid, actor.id(), name == null ? "" : name));
    }

    /** Presença: em qual tópico cada pessoa está (temporário, não é gravado). */
    @PostMapping("/{id}/presence")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void presence(@RequestAttribute Actor actor, @PathVariable String id, @RequestBody JsonNode body) {
        UUID uuid = Input.id(id);
        access.view(actor, uuid);
        var f = new Input(body);
        f.only("topicId", "editing");
        String topic = body.path("topicId").isTextual() && body.path("topicId").textValue().matches(ID) ? body.path("topicId").textValue() : null;
        boolean editing = f.has("editing") && f.bool("editing");
        String name = db.sql.queryForObject("SELECT name FROM members WHERE id=?", String.class, actor.id());
        events.presence(uuid, actor.id(), name == null ? "" : name, topic, editing);
    }

    // ================================================================== apoio

    private JsonNode lock(UUID id) {
        return db.require("Mapa não encontrado.",
            "SELECT jsonb_build_object('id',id,'name',name,'description',description,'projectId',project_id,'state',state,'revision',revision) FROM mind_maps WHERE id=? FOR UPDATE",
            id);
    }

    private JsonNode move(Actor actor, String id, String from, String to) {
        UUID uuid = Input.id(id);
        Access a = access.manage(actor, uuid);
        lock(uuid);
        if (!from.equals(a.state())) throw ApiError.invalid("arquivado".equals(to) ? "Só mapas ativos podem ser arquivados." : "O mapa não está arquivado.");
        db.sql.update("UPDATE mind_maps SET state=?,updated_by=?,updated_at=clock_timestamp() WHERE id=?", to, actor.id(), uuid);
        events.publish(uuid, "state", Map.of("state", to));
        return get(actor, id);
    }

    private UUID project(Input f, JsonNode body) {
        if (!f.has("projectId") || body.path("projectId").isNull()) return null;
        UUID project = f.optionalId("projectId");
        Integer found = db.sql.queryForObject("SELECT count(*) FROM projects WHERE id=?", Integer.class, project);
        if (found == null || found == 0) throw ApiError.invalid("Projeto não encontrado.");
        return project;
    }

    private UUID snapshot(UUID map, int revision, Checked content, String kind, String label, UUID author) {
        UUID id = UUID.randomUUID();
        db.sql.update("INSERT INTO mind_map_revisions(id,map_id,revision,content,topic_count,kind,label,author_id) VALUES(?,?,?,?::jsonb,?,?,?,?)",
            id, map, revision, content.json(), content.topics(), kind, label, author);
        return id;
    }

    private String write(JsonNode node) {
        try { return json.writeValueAsString(node); }
        catch (JsonProcessingException error) { throw ApiError.invalid("JSON inválido."); }
    }

    /** Todos os arquivos citados precisam pertencer a este mapa e estar concluídos. */
    void requireAssets(UUID map, Set<String> ids) {
        if (ids.isEmpty()) return;
        Integer ok = db.sql.queryForObject("""
            SELECT count(*) FROM mind_map_assets a JOIN mind_map_blobs b ON b.id=a.blob_id
            WHERE a.map_id=? AND a.id = ANY(?::uuid[]) AND b.state='pronto'""", Integer.class, map, Store.array(new ArrayList<>(ids)));
        if (ok == null || ok != ids.size()) throw ApiError.invalid("Há arquivo ainda não enviado ou indisponível neste mapa.");
    }

    // ================================================================== conteúdo

    record Checked(String json, int topics, String search, Set<String> assets) {}

    /**
     * Valida o desenho: exatamente um tópico central, pais existentes e sem ciclos, conexões entre tópicos do mapa
     * (nunca de um tópico com ele mesmo), coordenadas finitas, textos e estilos simples e links seguros.
     * Campos desconhecidos são recusados.
     */
    Checked check(JsonNode content) {
        if (!content.isObject()) throw ApiError.invalid("Conteúdo do mapa inválido.");
        content.fieldNames().forEachRemaining(key -> { if (!CONTENT_KEYS.contains(key)) throw ApiError.invalid("Campo inválido no mapa: " + key); });
        if (content.path("schema").asInt(-1) != 1 || !content.path("schema").isIntegralNumber()) throw ApiError.invalid("Versão do mapa inválida.");
        if (content.has("theme") && !(content.path("theme").isTextual() && THEMES.contains(content.path("theme").textValue()))) throw ApiError.invalid("Tema do mapa inválido.");
        JsonNode topics = content.path("topics");
        JsonNode edges = content.path("edges");
        if (!topics.isArray() || topics.isEmpty()) throw ApiError.invalid("O mapa precisa de um tópico central.");
        if (topics.size() > MAX_TOPICS) throw ApiError.invalid("Limite de " + MAX_TOPICS + " tópicos por mapa. Divida o mapa em partes.");
        if (!edges.isArray() || edges.size() > MAX_EDGES) throw ApiError.invalid("Conexões inválidas.");

        Map<String, String> parent = new HashMap<>();
        Set<String> assets = new HashSet<>();
        int centers = 0;
        StringBuilder search = new StringBuilder();
        for (JsonNode t : topics) {
            if (!t.isObject()) throw ApiError.invalid("Tópico inválido.");
            t.fieldNames().forEachRemaining(key -> { if (!TOPIC_KEYS.contains(key)) throw ApiError.invalid("Campo inválido no tópico: " + key); });
            String id = key(t, "id");
            if (parent.containsKey(id)) throw ApiError.invalid("Tópico repetido no mapa.");
            String p = t.path("parentId").isNull() || t.path("parentId").isMissingNode() ? null : key(t, "parentId");
            if (t.has("center") && !t.path("center").isBoolean()) throw ApiError.invalid("Tópico inválido.");
            boolean center = t.path("center").asBoolean(false);
            if (center) { centers++; if (p != null) throw ApiError.invalid("O tópico central não pode ter pai."); }
            parent.put(id, p);
            String title = text(t, "title", 2000, true);
            String note = text(t, "note", 50000, false);
            rich(t.path("rich"), title);
            coordinate(t, "x");
            coordinate(t, "y");
            range(t, "width", 60, 1200);
            if (t.has("order") && !(t.path("order").isNumber() && Double.isFinite(t.path("order").asDouble()))) throw ApiError.invalid("Ordem de tópico inválida.");
            if (t.has("locked") && !t.path("locked").isBoolean()) throw ApiError.invalid("Tópico inválido.");
            style(t.path("style"));
            style(t.path("branch"));
            text(t, "icon", 16, false);
            text(t, "label", 60, false);
            text(t, "imageAlt", 300, false);
            range(t, "imageWidth", 40, 1200);
            if (t.has("imageId") && !t.path("imageId").isNull()) {
                JsonNode img = t.path("imageId");
                if (!img.isTextual() || !img.textValue().matches(UUID_RE)) throw ApiError.invalid("Imagem inválida no tópico.");
                assets.add(img.textValue());
            }
            JsonNode files = t.path("files");
            if (!files.isMissingNode() && !files.isNull()) {
                if (!files.isArray() || files.size() > 20) throw ApiError.invalid("Limite de 20 arquivos por tópico.");
                for (JsonNode file : files) {
                    if (!file.isObject() || file.size() > 2 || !file.path("id").isTextual() || !file.path("id").textValue().matches(UUID_RE)) throw ApiError.invalid("Arquivo inválido no tópico.");
                    text(file, "name", 255, true);
                    assets.add(file.path("id").textValue());
                }
            }
            JsonNode links = t.path("links");
            if (!links.isMissingNode() && !links.isNull()) {
                if (!links.isArray() || links.size() > 50) throw ApiError.invalid("Limite de 50 links por tópico.");
                for (JsonNode link : links) {
                    if (!link.isObject() || link.size() > 3) throw ApiError.invalid("Link inválido no tópico.");
                    key(link, "id");
                    text(link, "title", 200, false);
                    String url = text(link, "url", 2048, true);
                    if (!safeLink(url)) throw ApiError.invalid("Link não permitido: use endereços http(s) sem usuário e senha, ou um endereço interno do portal.");
                    search.append(' ').append(link.path("title").asText(""));
                }
            }
            if (search.length() < 200_000) search.append(title).append(' ').append(note).append(' ').append(t.path("label").asText("")).append(' ');
        }
        if (centers != 1) throw ApiError.invalid("O mapa precisa de exatamente um tópico central.");
        for (var entry : parent.entrySet()) {
            if (entry.getValue() != null && !parent.containsKey(entry.getValue())) throw ApiError.invalid("Tópico com pai inexistente.");
        }
        Set<String> safe = new HashSet<>();
        for (String start : parent.keySet()) {
            Set<String> path = new HashSet<>();
            String cur = start;
            while (cur != null && !safe.contains(cur)) {
                if (!path.add(cur)) throw ApiError.invalid("Um tópico não pode ser pai de si mesmo ou de um ancestral.");
                cur = parent.get(cur);
            }
            safe.addAll(path);
        }
        Set<String> edgeIds = new HashSet<>();
        for (JsonNode e : edges) {
            if (!e.isObject()) throw ApiError.invalid("Conexão inválida.");
            e.fieldNames().forEachRemaining(key -> { if (!EDGE_KEYS.contains(key)) throw ApiError.invalid("Campo inválido na conexão: " + key); });
            if (!edgeIds.add(key(e, "id"))) throw ApiError.invalid("Conexão repetida no mapa.");
            String from = key(e, "from"), to = key(e, "to");
            if (!parent.containsKey(from) || !parent.containsKey(to)) throw ApiError.invalid("Conexão com tópico inexistente.");
            if (from.equals(to)) throw ApiError.invalid("Um tópico não pode se conectar a ele mesmo.");
            text(e, "label", 500, false);
            range(e, "labelPos", 0.05, 0.95);
            style(e.path("style"));
            for (String side : List.of("fromSide", "toSide")) {
                if (e.has(side) && !(e.path(side).isTextual() && SIDES.contains(e.path(side).textValue()))) throw ApiError.invalid("Ponta de conexão inválida.");
            }
            JsonNode bend = e.path("bend");
            if (!bend.isMissingNode() && !bend.isNull()) offset(bend);
            JsonNode points = e.path("points");
            if (!points.isMissingNode() && !points.isNull()) {
                if (!points.isArray() || points.size() > 20) throw ApiError.invalid("Pontos de conexão inválidos.");
                for (JsonNode pt : points) offset(pt);
            }
        }
        String serialized = write(content);
        if (serialized.length() > MAX_CONTENT_CHARS) throw ApiError.invalid("O mapa ficou grande demais para salvar. Divida o mapa em partes.");
        String text = search.length() > 200_000 ? search.substring(0, 200_000) : search.toString();
        return new Checked(serialized, topics.size(), text.replace('\u0000', ' '), assets);
    }

    /** Novos identificadores para uma cópia, mantendo hierarquia e conexões internas. */
    JsonNode remap(JsonNode content) {
        ObjectNode copy = content.deepCopy();
        Map<String, String> ids = new HashMap<>();
        for (JsonNode t : copy.path("topics")) ids.put(t.path("id").asText(), "t" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        for (JsonNode t : copy.path("topics")) {
            ObjectNode topic = (ObjectNode) t;
            topic.put("id", ids.get(topic.path("id").asText()));
            if (topic.hasNonNull("parentId")) topic.put("parentId", ids.get(topic.path("parentId").asText()));
            for (JsonNode link : topic.path("links")) ((ObjectNode) link).put("id", "l" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        }
        ArrayNode edges = copy.has("edges") && copy.path("edges").isArray() ? (ArrayNode) copy.path("edges") : copy.putArray("edges");
        for (JsonNode e : edges) {
            ObjectNode edge = (ObjectNode) e;
            edge.put("id", "e" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
            edge.put("from", ids.get(edge.path("from").asText()));
            edge.put("to", ids.get(edge.path("to").asText()));
        }
        return copy;
    }

    static List<String> assetRefs(JsonNode topic) {
        List<String> out = new ArrayList<>();
        if (topic.path("imageId").isTextual()) out.add(topic.path("imageId").textValue());
        for (JsonNode f : topic.path("files")) if (f.path("id").isTextual()) out.add(f.path("id").textValue());
        return out;
    }

    static void replaceAssets(ObjectNode content, Map<String, String> ids) {
        for (JsonNode t : content.path("topics")) {
            ObjectNode topic = (ObjectNode) t;
            if (topic.path("imageId").isTextual()) {
                String fresh = ids.get(topic.path("imageId").textValue());
                if (fresh == null) topic.remove(List.of("imageId", "imageWidth", "imageAlt")); else topic.put("imageId", fresh);
            }
            if (topic.path("files").isArray()) {
                ArrayNode kept = topic.putArray("files_tmp");
                for (JsonNode f : (ArrayNode) topic.path("files")) {
                    String fresh = ids.get(f.path("id").asText());
                    if (fresh != null) { ObjectNode c = f.deepCopy(); c.put("id", fresh); kept.add(c); }
                }
                topic.set("files", kept);
                topic.remove("files_tmp");
            }
        }
    }

    static boolean safeLink(String url) {
        String u = url.strip();
        if (u.isEmpty() || u.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) return false;
        if (u.startsWith("/")) return !u.startsWith("//") && !u.contains("\\");
        try {
            URI uri = new URI(u);
            String scheme = uri.getScheme();
            if (scheme == null) return false;
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return false;
            if (uri.getRawUserInfo() != null) return false;
            return uri.getHost() != null && !uri.getHost().isBlank();
        } catch (URISyntaxException error) {
            return false;
        }
    }

    private static String key(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (!v.isTextual() || !v.textValue().matches(ID)) throw ApiError.invalid("Identificador inválido no mapa.");
        return v.textValue();
    }

    private static String text(JsonNode node, String field, int max, boolean required) {
        JsonNode v = node.path(field);
        if (v.isMissingNode() || v.isNull()) {
            if (required) throw ApiError.invalid("Texto obrigatório no mapa.");
            return "";
        }
        if (!v.isTextual() || v.textValue().length() > max || v.textValue().indexOf(0) >= 0) throw ApiError.invalid("Texto muito longo ou inválido no mapa (máximo " + max + " caracteres).");
        return v.textValue();
    }

    private static void range(JsonNode node, String field, double min, double max) {
        if (!node.has(field) || node.path(field).isNull()) return;
        JsonNode v = node.path(field);
        if (!v.isNumber() || !Double.isFinite(v.asDouble()) || v.asDouble() < min || v.asDouble() > max) throw ApiError.invalid("Valor inválido no mapa: " + field + ".");
    }

    private static void coordinate(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (!v.isNumber() || !Double.isFinite(v.asDouble()) || Math.abs(v.asDouble()) > MAX_COORD) throw ApiError.invalid("Posição inválida no mapa.");
    }

    private static void offset(JsonNode node) {
        if (!node.isObject() || node.size() > 2) throw ApiError.invalid("Curva de conexão inválida.");
        coordinate(node, "dx");
        coordinate(node, "dy");
    }

    /** Título formatado: trechos de texto com negrito/itálico/sublinhado/tachado/cor; o texto somado deve ser o título. */
    private static void rich(JsonNode rich, String title) {
        if (rich.isMissingNode() || rich.isNull()) return;
        if (!rich.isArray() || rich.size() > 400) throw ApiError.invalid("Formatação do título inválida.");
        StringBuilder plain = new StringBuilder();
        for (JsonNode run : rich) {
            if (!run.isObject()) throw ApiError.invalid("Formatação do título inválida.");
            run.fields().forEachRemaining(e -> {
                String k = e.getKey();
                JsonNode v = e.getValue();
                boolean ok = switch (k) {
                    case "t" -> v.isTextual();
                    case "b", "i", "u", "s" -> v.isBoolean();
                    case "c" -> v.isTextual() && v.textValue().matches("#[0-9a-fA-F]{6}");
                    default -> false;
                };
                if (!ok) throw ApiError.invalid("Formatação do título inválida.");
            });
            plain.append(run.path("t").asText(""));
        }
        if (!plain.toString().equals(title)) throw ApiError.invalid("Formatação do título não corresponde ao texto.");
    }

    /** Estilos: objeto pequeno só com valores simples (texto curto, número finito ou verdadeiro/falso). */
    private static void style(JsonNode style) {
        if (style.isMissingNode() || style.isNull()) return;
        if (!style.isObject() || style.size() > 24) throw ApiError.invalid("Estilo inválido no mapa.");
        style.fields().forEachRemaining(entry -> {
            JsonNode v = entry.getValue();
            boolean ok = entry.getKey().matches("[A-Za-z]{1,32}") && (v.isBoolean() || v.isNull()
                || (v.isNumber() && Double.isFinite(v.asDouble()) && Math.abs(v.asDouble()) <= 100_000)
                || (v.isTextual() && v.textValue().length() <= 60 && v.textValue().matches("[#A-Za-z0-9 .,()%-]*")));
            if (!ok) throw ApiError.invalid("Estilo inválido no mapa.");
        });
    }
}
