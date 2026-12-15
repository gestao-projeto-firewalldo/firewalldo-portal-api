package com.firewalldo.portal;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * V1.2.07 — eventos em tempo real do Mapa mental (Server-Sent Events, uma conexão por mapa aberto).
 * Cada evento leva uma sequência crescente; quem reconecta recarrega o mapa e recupera o que perdeu.
 * Eventos de gravação só são enviados depois do commit. A cada 25 s confirma o acesso de cada conexão
 * e encerra a de quem perdeu permissão (ou foi desativado).
 */
@Component
class MindMapEvents {
    record Client(UUID memberId, String memberName, String color, SseEmitter emitter) {}
    record Presence(UUID memberId, String name, String color, String topicId, boolean editing, long at) {}

    private final Map<UUID, List<Client>> clients = new ConcurrentHashMap<>();
    private final Map<UUID, Map<UUID, Presence>> presence = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();
    private final ObjectMapper json;
    private final MindMapAccess access;
    private static final String[] COLORS = {"#2563eb", "#16a34a", "#db2777", "#f59e0b", "#7c3aed", "#0891b2", "#ea580c", "#dc2626"};

    MindMapEvents(ObjectMapper json, MindMapAccess access) { this.json = json; this.access = access; }

    SseEmitter subscribe(UUID mapId, UUID memberId, String memberName) {
        SseEmitter emitter = new SseEmitter(0L);
        String color = COLORS[Math.floorMod(memberId.hashCode(), COLORS.length)];
        Client client = new Client(memberId, memberName, color, emitter);
        clients.computeIfAbsent(mapId, k -> new CopyOnWriteArrayList<>()).add(client);
        Runnable remove = () -> drop(mapId, client);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(e -> remove.run());
        send(mapId, client, "hello", Map.of("color", color));
        broadcastPresence(mapId);
        return emitter;
    }

    private void drop(UUID mapId, Client client) {
        List<Client> list = clients.get(mapId);
        if (list != null) {
            list.remove(client);
            if (list.isEmpty()) clients.remove(mapId);
        }
        boolean stillHere = list != null && list.stream().anyMatch(c -> c.memberId().equals(client.memberId()));
        if (!stillHere) {
            Map<UUID, Presence> p = presence.get(mapId);
            if (p != null) p.remove(client.memberId());
            broadcastPresence(mapId);
        }
    }

    void presence(UUID mapId, UUID memberId, String name, String topicId, boolean editing) {
        String color = COLORS[Math.floorMod(memberId.hashCode(), COLORS.length)];
        presence.computeIfAbsent(mapId, k -> new ConcurrentHashMap<>())
            .put(memberId, new Presence(memberId, name, color, topicId, editing, System.currentTimeMillis()));
        broadcastPresence(mapId);
    }

    private void broadcastPresence(UUID mapId) {
        List<Client> list = clients.getOrDefault(mapId, List.of());
        Map<UUID, Presence> p = presence.getOrDefault(mapId, Map.of());
        Map<UUID, Map<String, Object>> people = new LinkedHashMap<>();
        for (Client c : list) {
            Presence at = p.get(c.memberId());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("memberId", c.memberId().toString());
            item.put("name", c.memberName());
            item.put("color", c.color());
            item.put("topicId", at == null ? null : at.topicId());
            item.put("editing", at != null && at.editing());
            people.putIfAbsent(c.memberId(), item);
        }
        publishNow(mapId, "presence", Map.of("people", new ArrayList<>(people.values())));
    }

    /** Envia depois do commit da transação atual (ou na hora, se não houver transação). */
    void publish(UUID mapId, String type, Map<String, ?> data) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { publishNow(mapId, type, data); }
            });
        } else publishNow(mapId, type, data);
    }

    /** Após mudança de participantes ou estado: encerra conexões de quem perdeu acesso. */
    void revalidate(UUID mapId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { check(mapId); }
            });
        } else check(mapId);
    }

    private void publishNow(UUID mapId, String type, Map<String, ?> data) {
        for (Client c : clients.getOrDefault(mapId, List.of())) send(mapId, c, type, data);
    }

    private void send(UUID mapId, Client c, String type, Map<String, ?> data) {
        try {
            Map<String, Object> body = new LinkedHashMap<>(data);
            body.put("seq", sequence.incrementAndGet());
            c.emitter().send(SseEmitter.event().name(type).data(json.writeValueAsString(body)));
        } catch (IOException | IllegalStateException error) {
            c.emitter().completeWithError(error);
            drop(mapId, c);
        }
    }

    private void check(UUID mapId) {
        for (Client c : clients.getOrDefault(mapId, List.of())) {
            boolean ok;
            try { ok = access.stillAllowed(c.memberId(), null, mapId); } catch (RuntimeException e) { ok = false; }
            if (!ok) {
                send(mapId, c, "revoked", Map.of("message", "Seu acesso a este mapa foi removido."));
                c.emitter().complete();
                drop(mapId, c);
            }
        }
    }

    @Scheduled(initialDelay = 25000, fixedDelay = 25000)
    public void heartbeat() {
        long stale = System.currentTimeMillis() - 90_000;
        for (UUID mapId : new ArrayList<>(clients.keySet())) {
            Map<UUID, Presence> p = presence.get(mapId);
            if (p != null) p.values().removeIf(x -> x.at() < stale);
            check(mapId);
            for (Client c : clients.getOrDefault(mapId, List.of())) {
                try { c.emitter().send(SseEmitter.event().comment("ping")); }
                catch (IOException | IllegalStateException error) { drop(mapId, c); }
            }
        }
    }
}
