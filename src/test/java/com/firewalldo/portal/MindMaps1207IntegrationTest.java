package com.firewalldo.portal;

import com.fasterxml.jackson.databind.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import jakarta.servlet.http.Cookie;
import java.security.MessageDigest;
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

/** V1.2.07: aba Mapa mental (biblioteca, desenho com revisão, papéis, arquivos, comentários, versões e modelos). */
@SpringBootTest(properties={"SESSION_SECURE=false","ADMIN_EMAIL=maps1207@example.test","ADMIN_PASSWORD=maps1207-test-password","AGENDA_INITIAL_DELAY_MS=3600000","NOTIFICATION_INITIAL_DELAY_MS=3600000","FINANCE_INITIAL_DELAY_MS=3600000","MINDMAP_JOBS_INITIAL_DELAY_MS=3600000"})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MindMaps1207IntegrationTest {
    static final EmbeddedPostgres PG;
    static {
        try { PG=EmbeddedPostgres.builder().setServerConfig("unix_socket_directories", "").setPort(0).start(); }
        catch(Exception e){throw new ExceptionInInitializerError(e);}
    }
    @DynamicPropertySource static void database(DynamicPropertyRegistry r){r.add("spring.datasource.url",()->PG.getJdbcUrl("postgres","postgres"));r.add("spring.datasource.username",()->"postgres");r.add("spring.datasource.password",()->"postgres");}
    @Autowired MockMvc mvc; @Autowired ObjectMapper json; @Autowired JdbcTemplate sql;
    Cookie root,user,other;
    String userId,otherId;
    JsonNode call(MockHttpServletRequestBuilder req,Cookie cookie,Object body,int expected)throws Exception {
        req.contentType("application/json").with(r->{r.setRemoteAddr("203.0.113.44");return r;});
        if(cookie!=null)req.cookie(cookie); if(body!=null)req.content(json.writeValueAsBytes(body));
        var result=mvc.perform(req).andReturn().getResponse();
        assertThat(result.getStatus()).as(result.getContentAsString()).isEqualTo(expected);
        String type=result.getContentType();
        return result.getContentAsByteArray().length==0||type==null||!type.contains("json")?json.nullNode():json.readTree(result.getContentAsByteArray());
    }
    Cookie login(String email,String password)throws Exception {
        return mvc.perform(post("/api/auth/login").contentType("application/json").content(json.writeValueAsBytes(Map.of("email",email,"senha",password)))).andReturn().getResponse().getCookie("fw_session");
    }
    static Map<String,Object> topic(String id,String parent,String title,int x,int y){
        Map<String,Object> t=new LinkedHashMap<>(); t.put("id",id); t.put("parentId",parent); t.put("title",title); t.put("x",x); t.put("y",y);
        if(parent==null&&id.equals("c"))t.put("center",true);
        return t;
    }
    static Map<String,Object> content(List<Map<String,Object>> topics,List<Map<String,Object>> edges){return Map.of("schema",1,"topics",topics,"edges",edges);}
    static Map<String,Object> simple(){
        return content(List.of(topic("c",null,"Aplicativo Firewalldo",0,0),topic("a","c","Animações",220,-90),topic("b","c","Código",220,-30),
          topic("d","c","Documentação",220,30),topic("p","c","Publicação",220,90),topic("t","c","Testes",220,150),topic("l",null,"Landing page",500,30)),
          List.of(Map.of("id","e1","from","d","to","l","label","divulga","bend",Map.of("dx",10,"dy",-20),"style",Map.of("arrow","end","color","#64748b"))));
    }
    @BeforeAll void accounts()throws Exception {
        root=login("maps1207@example.test","maps1207-test-password");
        userId=call(post("/api/users"),root,Map.of("name","user1207","email","user1207@example.test","role","usuario","title","","senha","member1207-test-password"),201).path("id").asText();
        otherId=call(post("/api/users"),root,Map.of("name","other1207","email","other1207@example.test","role","usuario","title","","senha","other1207-test-password"),201).path("id").asText();
        user=login("user1207@example.test","member1207-test-password");
        other=login("other1207@example.test","other1207-test-password");
    }

    @Test void createSaveConflictAndSearch()throws Exception {
        JsonNode map=call(post("/api/mind-maps"),user,Map.of("name","Aplicativo Firewalldo","description","Planejamento","content",simple()),201);
        String id=map.path("id").asText();
        assertThat(map.path("revision").asInt()).isEqualTo(1);
        assertThat(map.path("canEdit").asBoolean()).isTrue();
        assertThat(map.path("myRole").asText()).isEqualTo("gestor");
        assertThat(map.path("content").path("topics").size()).isEqualTo(7);
        Map<String,Object> changed=content(List.of(topic("c",null,"Aplicativo Firewalldo",0,0),topic("a","c","Animações",260,-120)),List.of());
        assertThat(call(put("/api/mind-maps/"+id+"/content"),user,Map.of("baseRevision",1,"content",changed),200).path("revision").asInt()).isEqualTo(2);
        call(put("/api/mind-maps/"+id+"/content"),user,Map.of("baseRevision",1,"content",simple()),409);
        JsonNode again=call(get("/api/mind-maps/"+id),user,null,200);
        assertThat(again.path("revision").asInt()).isEqualTo(2);
        assertThat(again.path("content").path("topics").get(1).path("x").asInt()).isEqualTo(260);
        JsonNode found=call(get("/api/mind-maps").param("q","animações"),user,null,200);
        assertThat(found.findValuesAsText("id")).contains(id);
        assertThat(found.get(0).path("matches").get(0).path("title").asText()).isEqualTo("Animações");
        call(patch("/api/mind-maps/"+id),user,Map.of("name","Novo nome"),200);
        assertThat(call(get("/api/mind-maps/"+id),user,null,200).path("content").path("topics").get(0).path("title").asText()).isEqualTo("Aplicativo Firewalldo");
        assertThat(sql.queryForObject("SELECT count(*) FROM mind_map_revisions WHERE map_id=?::uuid",Integer.class,id)).isGreaterThanOrEqualTo(1);
    }

    @Test void rejectsInvalidDrawings()throws Exception {
        call(post("/api/mind-maps"),user,Map.of("name","Inválido","content",content(List.of(topic("x",null,"Solto",0,0)),List.of())),400);
        call(post("/api/mind-maps"),user,Map.of("name","Ciclo","content",content(List.of(topic("c",null,"C",0,0),topic("a","b","A",0,0),topic("b","a","B",0,0)),List.of())),400);
        call(post("/api/mind-maps"),user,Map.of("name","Laço","content",content(List.of(topic("c",null,"C",0,0),topic("a","c","A",1,1)),List.of(Map.of("id","e","from","a","to","a")))),400);
        var badStyle=new ArrayList<Map<String,Object>>(List.of(topic("c",null,"C",0,0)));
        badStyle.get(0).put("style",Map.of("fill","url(javascript:alert(1))"));
        call(post("/api/mind-maps"),user,Map.of("name","Estilo","content",content(badStyle,List.of())),400);
        var badLink=new ArrayList<Map<String,Object>>(List.of(topic("c",null,"C",0,0)));
        badLink.get(0).put("links",List.of(Map.of("id","l1","url","javascript:alert(1)")));
        call(post("/api/mind-maps"),user,Map.of("name","Link","content",content(badLink,List.of())),400);
        var foreignFile=new ArrayList<Map<String,Object>>(List.of(topic("c",null,"C",0,0)));
        foreignFile.get(0).put("files",List.of(Map.of("id",UUID.randomUUID().toString(),"name","x.pdf")));
        call(post("/api/mind-maps"),user,Map.of("name","Arquivo","content",content(foreignFile,List.of())),400);
        assertThat(sql.queryForObject("SELECT count(*) FROM mind_maps WHERE name IN ('Inválido','Ciclo','Laço','Estilo','Link','Arquivo')",Integer.class)).isZero();
    }

    @Test void rolesAccessAndRevocation()throws Exception {
        String id=call(post("/api/mind-maps"),user,Map.of("name","Papéis","content",simple()),201).path("id").asText();
        call(get("/api/mind-maps/"+id),other,null,404);
        assertThat(call(get("/api/mind-maps"),other,null,200).findValuesAsText("id")).doesNotContain(id);
        call(get("/api/mind-maps/"+id),root,null,200);
        // leitor: vê, não comenta nem edita
        call(put("/api/mind-maps/"+id+"/members"),user,Map.of("members",List.of(Map.of("memberId",otherId,"role","leitor","canExport",false))),200);
        JsonNode asReader=call(get("/api/mind-maps/"+id),other,null,200);
        assertThat(asReader.path("canEdit").asBoolean()).isFalse();
        assertThat(asReader.path("canComment").asBoolean()).isFalse();
        call(put("/api/mind-maps/"+id+"/content"),other,Map.of("baseRevision",1,"content",simple()),403);
        call(post("/api/mind-maps/"+id+"/comments"),other,Map.of("topicId","d","message","oi"),403);
        call(get("/api/mind-maps/"+id+"/assets/"+UUID.randomUUID()).param("download","1"),other,null,403);
        // comentarista: comenta, não edita nem compartilha
        call(put("/api/mind-maps/"+id+"/members"),user,Map.of("members",List.of(Map.of("memberId",otherId,"role","comentarista","canExport",false))),200);
        call(post("/api/mind-maps/"+id+"/comments"),other,Map.of("topicId","d","topicTitle","Documentação","message","Revisar @user1207","mentions",List.of(userId)),201);
        call(put("/api/mind-maps/"+id+"/members"),other,Map.of("members",List.of()),403);
        assertThat(sql.queryForObject("SELECT count(*) FROM notifications WHERE member_id=?::uuid AND link LIKE ?",Integer.class,userId,"/mapas-mentais/"+id+"%")).isEqualTo(1);
        // editor: edita, mas não exclui nem compartilha
        call(put("/api/mind-maps/"+id+"/members"),user,Map.of("members",List.of(Map.of("memberId",otherId,"role","editor","canExport",false))),200);
        call(put("/api/mind-maps/"+id+"/content"),other,Map.of("baseRevision",1,"content",simple()),200);
        call(delete("/api/mind-maps/"+id),other,null,403);
        call(post("/api/mind-maps/"+id+"/archive"),other,null,403);
        // revogar
        call(put("/api/mind-maps/"+id+"/members"),user,Map.of("members",List.of()),200);
        call(get("/api/mind-maps/"+id),other,null,404);
        call(put("/api/mind-maps/"+id+"/content"),other,Map.of("baseRevision",2,"content",simple()),404);
    }

    @Test void filesUploadInChunksAndValidate()throws Exception {
        String id=call(post("/api/mind-maps"),user,Map.of("name","Arquivos","content",simple()),201).path("id").asText();
        byte[] png=Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");
        String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png));
        JsonNode start=call(post("/api/mind-maps/"+id+"/assets"),user,Map.of("name","pixel.png","mime","image/png","size",png.length,"sha256",sha),201);
        String asset=start.path("id").asText();
        // ainda não pode ser usado nem servido
        Map<String,Object> withImage=new LinkedHashMap<>(simple());
        var topics=new ArrayList<Map<String,Object>>((List<Map<String,Object>>)withImage.get("topics"));
        var d=new LinkedHashMap<>(topics.get(3)); d.put("imageId",asset); topics.set(3,d); withImage.put("topics",topics);
        call(put("/api/mind-maps/"+id+"/content"),user,Map.of("baseRevision",1,"content",withImage),400);
        call(get("/api/mind-maps/"+id+"/assets/"+asset),user,null,404);
        call(put("/api/mind-maps/"+id+"/assets/"+asset+"/chunks/0"),user,Map.of("data",Base64.getEncoder().encodeToString(png)),204);
        assertThat(call(post("/api/mind-maps/"+id+"/assets/"+asset+"/complete"),user,null,200).path("state").asText()).isEqualTo("pronto");
        call(put("/api/mind-maps/"+id+"/content"),user,Map.of("baseRevision",1,"content",withImage),200);
        var res=mvc.perform(get("/api/mind-maps/"+id+"/assets/"+asset).cookie(user)).andReturn();
        res.getAsyncResult();
        // tipo errado (texto dizendo ser PNG) é recusado na conclusão
        byte[] fake="nao sou png".getBytes();
        String sha2=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(fake));
        String bad=call(post("/api/mind-maps/"+id+"/assets"),user,Map.of("name","falso.png","mime","image/png","size",fake.length,"sha256",sha2),201).path("id").asText();
        call(put("/api/mind-maps/"+id+"/assets/"+bad+"/chunks/0"),user,Map.of("data",Base64.getEncoder().encodeToString(fake)),204);
        call(post("/api/mind-maps/"+id+"/assets/"+bad+"/complete"),user,null,400);
        call(post("/api/mind-maps/"+id+"/assets"),user,Map.of("name","virus.exe","mime","application/x-msdownload","size",10,"sha256",sha),400);
        call(post("/api/mind-maps/"+id+"/assets"),user,Map.of("name","grande.png","mime","image/png","size",11L*1024*1024,"sha256",sha),400);
        // duplicar copia a referência com novo identificador
        JsonNode copy=call(post("/api/mind-maps/"+id+"/duplicate"),user,null,201);
        String copied=copy.path("content").path("topics").get(3).path("imageId").asText();
        assertThat(copied).isNotEmpty().isNotEqualTo(asset);
        assertThat(sql.queryForObject("SELECT count(*) FROM mind_map_assets WHERE id=?::uuid AND map_id=?::uuid",Integer.class,copied,copy.path("id").asText())).isEqualTo(1);
    }

    @Test void revisionsMilestoneAndRestore()throws Exception {
        String id=call(post("/api/mind-maps"),user,Map.of("name","Versões","content",simple()),201).path("id").asText();
        JsonNode mark=call(post("/api/mind-maps/"+id+"/revisions"),user,Map.of("label","Aprovado"),201);
        call(put("/api/mind-maps/"+id+"/content"),user,Map.of("baseRevision",1,"content",content(List.of(topic("c",null,"Vazio",0,0)),List.of())),200);
        call(post("/api/mind-maps/"+id+"/comments"),user,Map.of("topicId","d","message","fica"),201);
        JsonNode restored=call(post("/api/mind-maps/"+id+"/revisions/"+mark.path("id").asText()+"/restore"),user,null,200);
        assertThat(restored.path("revision").asInt()).isEqualTo(3);
        assertThat(restored.path("content").path("topics").size()).isEqualTo(7);
        JsonNode list=call(get("/api/mind-maps/"+id+"/revisions"),user,null,200);
        assertThat(list.findValuesAsText("kind")).contains("marco","pre_restauracao","restauracao");
        // comentários não voltam no tempo
        assertThat(call(get("/api/mind-maps/"+id+"/comments"),user,null,200).size()).isEqualTo(1);
    }

    @Test void statesTemplatesFavoritesAndExportAudit()throws Exception {
        String id=call(post("/api/mind-maps"),user,Map.of("name","Estados","content",simple()),201).path("id").asText();
        call(put("/api/mind-maps/"+id+"/favorite"),user,Map.of("favorite",true),200);
        assertThat(call(get("/api/mind-maps/"+id),user,null,200).path("favorite").asBoolean()).isTrue();
        assertThat(call(get("/api/mind-maps/"+id),root,null,200).path("favorite").asBoolean()).isFalse();
        JsonNode tpl=call(post("/api/mind-maps/"+id+"/template"),user,Map.of("name","Modelo de app"),201);
        assertThat(call(get("/api/mind-maps/templates"),other,null,200).findValuesAsText("id")).contains(tpl.path("id").asText());
        call(delete("/api/mind-maps/templates/"+tpl.path("id").asText()),other,null,403);
        call(post("/api/mind-maps/"+id+"/exports"),user,Map.of("format","pdf"),204);
        assertThat(sql.queryForObject("SELECT count(*) FROM audit_logs WHERE entity='mind_maps' AND entity_id=? AND action='exportacao'",Integer.class,id)).isEqualTo(1);
        call(put("/api/mind-maps/"+id+"/view"),user,Map.of("view",Map.of("collapsed",List.of("d"),"camera",Map.of("x",1,"y",2,"z",1))),200);
        assertThat(call(get("/api/mind-maps/"+id+"/view"),user,null,200).path("collapsed").get(0).asText()).isEqualTo("d");
        call(post("/api/mind-maps/"+id+"/archive"),user,null,200);
        JsonNode archived=call(get("/api/mind-maps/"+id),user,null,200);
        assertThat(archived.path("canEdit").asBoolean()).isFalse();
        call(put("/api/mind-maps/"+id+"/content"),user,Map.of("baseRevision",archived.path("revision").asInt(),"content",simple()),400);
        call(post("/api/mind-maps/"+id+"/unarchive"),user,null,200);
        call(delete("/api/mind-maps/"+id),user,null,200);
        call(delete("/api/mind-maps/"+id+"/permanent"),user,null,403);
        call(post("/api/mind-maps/"+id+"/restore"),user,null,200);
        call(delete("/api/mind-maps/"+id+"/permanent"),root,null,400);
        call(delete("/api/mind-maps/"+id),user,null,200);
        call(delete("/api/mind-maps/"+id+"/permanent"),root,null,204);
        call(get("/api/mind-maps/"+id),root,null,404);
        assertThat(sql.queryForObject("SELECT count(*) FROM audit_logs WHERE entity='mind_maps' AND entity_id=? AND action='exclusao'",Integer.class,id)).isEqualTo(1);
    }
}
