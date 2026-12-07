package com.firewalldo.portal;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import jakarta.servlet.http.Cookie;
import java.time.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties={"SESSION_SECURE=false","ADMIN_EMAIL=driver1120@example.test","ADMIN_PASSWORD=driver1120-test-password","AGENDA_INITIAL_DELAY_MS=3600000","NOTIFICATION_INITIAL_DELAY_MS=3600000","FINANCE_INITIAL_DELAY_MS=3600000"})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Ideas1205IntegrationTest {
    static final EmbeddedPostgres PG;
    static {
        try { PG=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories", "").setPort(0).start(); }
        catch(Exception e){throw new ExceptionInInitializerError(e);}
    }
    @DynamicPropertySource static void database(DynamicPropertyRegistry r){r.add("spring.datasource.url",()->PG.getJdbcUrl("postgres","postgres"));r.add("spring.datasource.username",()->"postgres");r.add("spring.datasource.password",()->"postgres");}
    @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired JdbcTemplate sql; @Autowired AgendaService agenda;
    Cookie root,admin,user,other; String rootId,adminId,userId,otherId;
    JsonNode call(MockHttpServletRequestBuilder req,Cookie cookie,Object body,int expected)throws Exception {
        req.contentType("application/json").with(r->{r.setRemoteAddr("203.0.113.42");return r;});
        if(cookie!=null)req.cookie(cookie); if(body!=null)req.content(json.writeValueAsBytes(body));
        var result=mvc.perform(req).andReturn().getResponse();
        assertThat(result.getStatus()).as(result.getContentAsString()).isEqualTo(expected);
        return result.getContentAsByteArray().length==0?json.nullNode():json.readTree(result.getContentAsByteArray());
    }
    Cookie login(String email,String password)throws Exception {
        return mvc.perform(post("/api/auth/login").contentType("application/json").content(json.writeValueAsBytes(Map.of("email",email,"senha",password)))).andReturn().getResponse().getCookie("fw_session");
    }
    String member(String name,String role)throws Exception {return call(post("/api/users"),root,Map.of("name",name,"email",name+"@example.test","role",role,"title","","senha","member1120-test-password"),201).path("id").asText();}
    @BeforeAll void accounts()throws Exception {
        root=login("driver1120@example.test","driver1120-test-password");rootId=call(get("/api/auth/me"),root,null,200).path("id").asText();
        adminId=member("administrator1120","admin"); userId=member("assignee1120","usuario"); otherId=member("other1120","usuario");
        admin=login("administrator1120@example.test","member1120-test-password"); user=login("assignee1120@example.test","member1120-test-password"); other=login("other1120@example.test","member1120-test-password");
    }



    JsonNode idea(Cookie author)throws Exception {
        return call(post("/api/ideas"),author,Map.of("title","Uma ideia original","description","Primeira linha.\nSegunda linha com acentuação.","category","video"),201);
    }
    JsonNode selected(String id,Cookie actor)throws Exception {
        for(JsonNode item:call(get("/api/ideas"),actor,null,200))if(item.path("id").asText().equals(id))return item;
        throw new AssertionError("Ideia ausente");
    }
    @Test void authorEditsFullContentAndPreservesIdentityStatusVotesAndDate()throws Exception {
        var before=idea(user);String id=before.path("id").asText();
        call(patch("/api/ideas/"+id),admin,Map.of("status","aprovada"),204);
        call(post("/api/ideas/"+id+"/vote"),other,Map.of(),204);
        String description="Descrição ampliada.\n\n"+"Conteúdo completo com ação e educação. ".repeat(200)+"\nÚLTIMA LINHA.";
        call(patch("/api/ideas/"+id),user,Map.of("title","Título editado pelo autor","description",description,"category","guia"),204);
        var after=selected(id,other);
        assertThat(after.path("title").asText()).isEqualTo("Título editado pelo autor");
        assertThat(after.path("description").asText()).isEqualTo(description);
        assertThat(after.path("category").asText()).isEqualTo("guia");
        assertThat(after.path("status").asText()).isEqualTo("aprovada");
        assertThat(after.path("authorId")).isEqualTo(before.path("authorId"));
        assertThat(after.path("createdAt")).isEqualTo(before.path("createdAt"));
        assertThat(after.path("votes").asInt()).isEqualTo(1);
        assertThat(after.path("votedByMe").asBoolean()).isTrue();
    }
    @Test void adminsEditOtherAuthorsAndPartialEditsPreserveOmittedFields()throws Exception {
        var before=idea(user);String id=before.path("id").asText();
        call(patch("/api/ideas/"+id),admin,Map.of("title","Edição do administrador"),204);
        var after=selected(id,user);assertThat(after.path("description")).isEqualTo(before.path("description"));
        assertThat(after.path("category")).isEqualTo(before.path("category"));
        call(patch("/api/ideas/"+id),root,Map.of("description",""),204);
        assertThat(selected(id,user).path("description").asText()).isEmpty();
    }
    @Test void otherMembersReadEverythingButCannotEditOrDelete()throws Exception {
        String id=idea(user).path("id").asText();
        assertThat(selected(id,other).path("description").asText()).contains("Segunda linha");
        call(patch("/api/ideas/"+id),other,Map.of("title","Não permitido"),403);
        call(delete("/api/ideas/"+id),other,null,403);
        call(patch("/api/ideas/"+id),null,Map.of("title","Sem sessão"),401);
        call(get("/api/ideas"),null,null,401);
        assertThat(selected(id,user).path("title").asText()).isEqualTo("Uma ideia original");
    }
    @Test void authorCannotChangeStatusEvenCombinedWithValidContent()throws Exception {
        var before=idea(user);String id=before.path("id").asText();
        call(patch("/api/ideas/"+id),user,Map.of("title","Não deve salvar","status","aprovada"),403);
        assertThat(selected(id,user)).isEqualTo(before);
    }
    @Test void rejectsInvalidAndProtectedFieldsWithoutPartialWrites()throws Exception {
        var before=idea(user);String id=before.path("id").asText();
        for(Object body:List.of(Map.of(),Map.of("title","ab"),Map.of("title","x".repeat(201)),
            Map.of("title","Válido","description","x".repeat(12001)),Map.of("title","Válido","category","inexistente"),
            Map.of("description",42),Map.of("authorId",otherId),Map.of("votes",999),Map.of("createdAt","2000-01-01"))) {
            call(patch("/api/ideas/"+id),root,body,400);
            assertThat(selected(id,user)).isEqualTo(before);
        }
        call(patch("/api/ideas/"+UUID.randomUUID()),user,Map.of("title","Ausente"),404);
        call(patch("/api/ideas/not-an-id"),root,Map.of("title","Inválido"),400);
    }
    @Test void editsAreAuditedWithActualActorAndBeforeAfterDescription()throws Exception {
        String id=idea(user).path("id").asText();
        call(patch("/api/ideas/"+id),user,Map.of("description","Texto final da proposta."),204);
        var reports=call(get("/api/reports").param("entity","ideas").param("q",id).param("action","edicao"),root,null,200);
        assertThat(reports.path("total").asInt()).isEqualTo(1);
        var event=reports.path("items").get(0);
        assertThat(event.path("actorId").asText()).isEqualTo(userId);
        assertThat(event.path("details").path("changes").path("description").path("before").asText()).contains("Primeira linha");
        assertThat(event.path("details").path("changes").path("description").path("after").asText()).isEqualTo("Texto final da proposta.");
    }
    @Test void statusVotingAndDeletionContinueWorkingAfterEditing()throws Exception {
        String id=idea(user).path("id").asText();
        call(patch("/api/ideas/"+id),user,Map.of("title","Ideia revisada"),204);
        call(patch("/api/ideas/"+id),admin,Map.of("status","arquivada"),204);
        call(post("/api/ideas/"+id+"/vote"),user,Map.of(),204);
        call(post("/api/ideas/"+id+"/vote"),user,Map.of(),204);
        assertThat(selected(id,user).path("votes").asInt()).isZero();
        assertThat(selected(id,user).path("status").asText()).isEqualTo("arquivada");
        call(delete("/api/ideas/"+id),admin,null,204);
        call(patch("/api/ideas/"+id),admin,Map.of("title","Removida"),404);
    }
}
