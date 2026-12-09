package com.firewalldo.portal;

import com.fasterxml.jackson.databind.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import jakarta.servlet.http.Cookie;
import java.util.*;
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

/** V1.2.06: reordenar os atalhos do Acesso rápido (arrastar e soltar). */
@SpringBootTest(properties={"SESSION_SECURE=false","ADMIN_EMAIL=shortcuts1206@example.test","ADMIN_PASSWORD=shortcuts1206-test-password","AGENDA_INITIAL_DELAY_MS=3600000","NOTIFICATION_INITIAL_DELAY_MS=3600000","FINANCE_INITIAL_DELAY_MS=3600000"})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Shortcuts1206IntegrationTest {
    static final EmbeddedPostgres PG;
    static {
        try { PG=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories", "").setPort(0).start(); }
        catch(Exception e){throw new ExceptionInInitializerError(e);}
    }
    @DynamicPropertySource static void database(DynamicPropertyRegistry r){r.add("spring.datasource.url",()->PG.getJdbcUrl("postgres","postgres"));r.add("spring.datasource.username",()->"postgres");r.add("spring.datasource.password",()->"postgres");}
    @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired JdbcTemplate sql;
    Cookie root,user;
    JsonNode call(MockHttpServletRequestBuilder req,Cookie cookie,Object body,int expected)throws Exception {
        req.contentType("application/json").with(r->{r.setRemoteAddr("203.0.113.43");return r;});
        if(cookie!=null)req.cookie(cookie); if(body!=null)req.content(json.writeValueAsBytes(body));
        var result=mvc.perform(req).andReturn().getResponse();
        assertThat(result.getStatus()).as(result.getContentAsString()).isEqualTo(expected);
        return result.getContentAsByteArray().length==0?json.nullNode():json.readTree(result.getContentAsByteArray());
    }
    Cookie login(String email,String password)throws Exception {
        return mvc.perform(post("/api/auth/login").contentType("application/json").content(json.writeValueAsBytes(Map.of("email",email,"senha",password)))).andReturn().getResponse().getCookie("fw_session");
    }
    List<String> ids(JsonNode list){List<String> out=new ArrayList<>();list.forEach(n->out.add(n.path("id").asText()));return out;}
    @BeforeAll void accounts()throws Exception {
        root=login("shortcuts1206@example.test","shortcuts1206-test-password");
        call(post("/api/users"),root,Map.of("name","common1206","email","common1206@example.test","role","usuario","title","","senha","member1206-test-password"),201);
        user=login("common1206@example.test","member1206-test-password");
    }

    @Test void reorderChangesOnlyPositionsAndKeepsEverythingElse()throws Exception {
        JsonNode before=call(get("/api/settings/shortcuts"),root,null,200);
        List<String> original=ids(before);
        assertThat(original.size()).isGreaterThan(2);
        sql.update("UPDATE shortcuts SET url='https://exemplo.test/a', image='data:image/png;base64,AAAA' WHERE id=?",original.get(0));
        Map<String,String> labels=new HashMap<>(); before.forEach(n->labels.put(n.path("id").asText(),n.path("label").asText()));

        List<String> wanted=new ArrayList<>(original); Collections.reverse(wanted);
        JsonNode after=call(put("/api/settings/shortcuts/order"),root,Map.of("ids",wanted),200);
        assertThat(ids(after)).containsExactlyElementsOf(wanted);
        assertThat(ids(call(get("/api/settings/shortcuts"),root,null,200))).containsExactlyElementsOf(wanted);
        after.forEach(n->assertThat(n.path("label").asText()).isEqualTo(labels.get(n.path("id").asText())));
        assertThat(sql.queryForObject("SELECT url FROM shortcuts WHERE id=?",String.class,original.get(0))).isEqualTo("https://exemplo.test/a");
        assertThat(sql.queryForObject("SELECT image FROM shortcuts WHERE id=?",String.class,original.get(0))).isEqualTo("data:image/png;base64,AAAA");
        assertThat(sql.queryForObject("SELECT count(*) FROM shortcuts",Integer.class)).isEqualTo(original.size());
    }

    @Test void missingAndUnknownIdsNeverDeleteOrCreate()throws Exception {
        List<String> current=ids(call(get("/api/settings/shortcuts"),root,null,200));
        String last=current.get(current.size()-1);
        JsonNode after=call(put("/api/settings/shortcuts/order"),root,Map.of("ids",List.of(last,"sc-nao-existe")),200);
        List<String> expected=new ArrayList<>(); expected.add(last); current.stream().filter(id->!id.equals(last)).forEach(expected::add);
        assertThat(ids(after)).containsExactlyElementsOf(expected);
        assertThat(sql.queryForObject("SELECT count(*) FROM shortcuts WHERE id='sc-nao-existe'",Integer.class)).isZero();
    }

    @Test void rejectsInvalidInputAndNonAdmins()throws Exception {
        List<String> current=ids(call(get("/api/settings/shortcuts"),root,null,200));
        call(put("/api/settings/shortcuts/order"),user,Map.of("ids",current),403);
        call(put("/api/settings/shortcuts/order"),root,Map.of("ids",List.of(current.get(0),current.get(0))),400);
        call(put("/api/settings/shortcuts/order"),root,Map.of("ids",List.of("x'); DROP TABLE shortcuts;--")),400);
        call(put("/api/settings/shortcuts/order"),root,Map.of("ids",current,"label","x"),400);
        assertThat(ids(call(get("/api/settings/shortcuts"),root,null,200))).containsExactlyElementsOf(current);
    }
}
