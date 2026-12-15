package com.firewalldo.portal;

import com.firewalldo.portal.SessionService.Actor;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * V1.2.07 — papéis do Mapa mental. O servidor é a autoridade em toda operação.
 * Administração do portal administra qualquer mapa; o proprietário é gestor; os demais dependem de mind_map_members.
 * Sem acesso, o mapa responde 404 (não revela nome, estado nem conteúdo).
 */
@Component
class MindMapAccess {
    enum Role {
        LEITOR(1), COMENTARISTA(2), EDITOR(3), GESTOR(4), ADMIN(5);
        final int level;
        Role(int level) { this.level = level; }
        boolean atLeast(Role other) { return level >= other.level; }
        String label() { return this == ADMIN ? "admin" : name().toLowerCase(); }
    }
    record Access(UUID mapId, Role role, boolean canExport, String state, UUID ownerId) {
        boolean view() { return true; }
        boolean comment() { return role.atLeast(Role.COMENTARISTA); }
        boolean edit() { return role.atLeast(Role.EDITOR) && "ativo".equals(state); }
        boolean manage() { return role.atLeast(Role.GESTOR); }
        boolean export() { return canExport || role.atLeast(Role.GESTOR); }
    }

    private final Store db;
    MindMapAccess(Store db) { this.db = db; }

    /** Papel efetivo do usuário no mapa, ou 404. */
    Access of(Actor actor, UUID mapId) {
        var rows = db.sql.query("""
            SELECT m.owner_id, m.state, mm.role, COALESCE(mm.can_export,false), a.active
            FROM mind_maps m
            JOIN members a ON a.id = ?
            LEFT JOIN mind_map_members mm ON mm.map_id = m.id AND mm.member_id = a.id
            WHERE m.id = ?""",
            (row, i) -> new Object[] { row.getObject(1, UUID.class), row.getString(2), row.getString(3), row.getBoolean(4), row.getBoolean(5) },
            actor.id(), mapId);
        if (rows.isEmpty()) throw ApiError.missing("Mapa não encontrado.");
        Object[] r = rows.get(0);
        UUID owner = (UUID) r[0];
        String state = (String) r[1];
        String member = (String) r[2];
        boolean export = (Boolean) r[3];
        boolean active = (Boolean) r[4];
        if (!active) throw ApiError.missing("Mapa não encontrado.");
        Role role;
        if (actor.admin()) role = Role.ADMIN;
        else if (owner.equals(actor.id())) role = Role.GESTOR;
        else if (member != null) role = Role.valueOf(member.toUpperCase());
        else throw ApiError.missing("Mapa não encontrado.");
        return new Access(mapId, role, export, state, owner);
    }

    Access view(Actor actor, UUID mapId) { return of(actor, mapId); }

    Access comment(Actor actor, UUID mapId) {
        Access a = of(actor, mapId);
        if (!a.comment()) throw ApiError.forbidden();
        if ("lixeira".equals(a.state())) throw ApiError.invalid("Mapa na lixeira: restaure para comentar.");
        return a;
    }

    Access edit(Actor actor, UUID mapId) {
        Access a = of(actor, mapId);
        if (!a.role().atLeast(Role.EDITOR)) throw ApiError.forbidden();
        if ("arquivado".equals(a.state())) throw ApiError.invalid("Mapa arquivado: desarquive para editar.");
        if ("lixeira".equals(a.state())) throw ApiError.invalid("Mapa na lixeira: restaure para editar.");
        return a;
    }

    Access manage(Actor actor, UUID mapId) {
        Access a = of(actor, mapId);
        if (!a.manage()) throw ApiError.forbidden();
        return a;
    }

    /** Ainda tem acesso? Usado pelos eventos em tempo real para encerrar quem perdeu permissão. */
    boolean stillAllowed(UUID memberId, String role, UUID mapId) {
        Integer ok = db.sql.queryForObject("""
            SELECT count(*) FROM mind_maps m JOIN members a ON a.id = ? AND a.active
            WHERE m.id = ? AND (a.role IN ('superadmin','admin') OR m.owner_id = a.id
              OR EXISTS (SELECT 1 FROM mind_map_members mm WHERE mm.map_id = m.id AND mm.member_id = a.id))""",
            Integer.class, memberId, mapId);
        return ok != null && ok > 0;
    }
}
