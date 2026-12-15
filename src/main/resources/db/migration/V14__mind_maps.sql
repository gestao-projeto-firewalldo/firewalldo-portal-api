-- V1.2.07: aba Mapa mental.
-- O desenho (tópicos, ramos e conexões) fica em mind_maps.content (JSON validado pela API) com revisão crescente.
-- Arquivos ficam no próprio PostgreSQL (mesmo backup do banco), divididos em partes de até 3 MB.
-- A auditoria existente registra as mudanças; desenho, mensagens e bytes de arquivos não entram nos valores antes/depois.

CREATE TABLE mind_maps (
  id uuid PRIMARY KEY,
  name text NOT NULL CHECK(length(name) BETWEEN 1 AND 200),
  description text NOT NULL DEFAULT '' CHECK(length(description)<=5000),
  project_id uuid REFERENCES projects(id) ON DELETE SET NULL,
  owner_id uuid NOT NULL REFERENCES members(id),
  state text NOT NULL DEFAULT 'ativo' CHECK(state IN ('ativo','arquivado','lixeira')),
  previous_state text CHECK(previous_state IS NULL OR previous_state IN ('ativo','arquivado')),
  content jsonb NOT NULL,
  revision integer NOT NULL DEFAULT 1 CHECK(revision>=1),
  topic_count integer NOT NULL DEFAULT 1 CHECK(topic_count BETWEEN 1 AND 5000),
  search_text text NOT NULL DEFAULT '',
  created_by uuid NOT NULL REFERENCES members(id),
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_by uuid REFERENCES members(id),
  updated_at timestamptz NOT NULL DEFAULT now(),
  trashed_at timestamptz
);
CREATE INDEX mind_maps_owner_idx ON mind_maps(owner_id,state,updated_at DESC);
CREATE INDEX mind_maps_state_idx ON mind_maps(state,updated_at DESC);

-- Participantes (o proprietário não fica aqui: é sempre gestor).
CREATE TABLE mind_map_members (
  map_id uuid NOT NULL REFERENCES mind_maps(id) ON DELETE CASCADE,
  member_id uuid NOT NULL REFERENCES members(id) ON DELETE CASCADE,
  role text NOT NULL CHECK(role IN ('leitor','comentarista','editor','gestor')),
  can_export boolean NOT NULL DEFAULT false,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(map_id,member_id)
);
CREATE INDEX mind_map_members_member_idx ON mind_map_members(member_id);

CREATE TABLE mind_map_favorites (
  map_id uuid NOT NULL REFERENCES mind_maps(id) ON DELETE CASCADE,
  member_id uuid NOT NULL REFERENCES members(id) ON DELETE CASCADE,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(map_id,member_id)
);

-- Preferências de visualização por pessoa (câmera, ramos recolhidos, minimapa). Não é conteúdo compartilhado.
CREATE TABLE mind_map_views (
  map_id uuid NOT NULL REFERENCES mind_maps(id) ON DELETE CASCADE,
  member_id uuid NOT NULL REFERENCES members(id) ON DELETE CASCADE,
  view jsonb NOT NULL DEFAULT '{}',
  updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(map_id,member_id)
);

-- Conteúdo binário (compartilhado entre cópias do mapa). Só fica 'pronto' depois de conferido.
CREATE TABLE mind_map_blobs (
  id uuid PRIMARY KEY,
  size bigint NOT NULL CHECK(size BETWEEN 1 AND 52428800),
  sha256 text NOT NULL CHECK(sha256 ~ '^[0-9a-f]{64}$'),
  mime text NOT NULL,
  chunk_size integer NOT NULL,
  chunk_count integer NOT NULL CHECK(chunk_count BETWEEN 1 AND 100),
  state text NOT NULL DEFAULT 'enviando' CHECK(state IN ('enviando','pronto')),
  created_by uuid REFERENCES members(id) ON DELETE SET NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE mind_map_blob_chunks (
  blob_id uuid NOT NULL REFERENCES mind_map_blobs(id) ON DELETE CASCADE,
  n integer NOT NULL CHECK(n>=0),
  data bytea NOT NULL,
  PRIMARY KEY(blob_id,n)
);
-- Arquivo associado a um mapa (imagem do tópico, anexo, áudio ou vídeo).
CREATE TABLE mind_map_assets (
  id uuid PRIMARY KEY,
  map_id uuid NOT NULL REFERENCES mind_maps(id) ON DELETE CASCADE,
  blob_id uuid NOT NULL REFERENCES mind_map_blobs(id),
  name text NOT NULL CHECK(length(name) BETWEEN 1 AND 255),
  kind text NOT NULL CHECK(kind IN ('imagem','audio','video','arquivo')),
  mime text NOT NULL,
  size bigint NOT NULL,
  created_by uuid REFERENCES members(id) ON DELETE SET NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX mind_map_assets_map_idx ON mind_map_assets(map_id);
CREATE INDEX mind_map_assets_blob_idx ON mind_map_assets(blob_id);

-- Discussões por tópico. topic_id é o identificador estável do tópico no desenho.
CREATE TABLE mind_map_threads (
  id uuid PRIMARY KEY,
  map_id uuid NOT NULL REFERENCES mind_maps(id) ON DELETE CASCADE,
  topic_id text NOT NULL CHECK(topic_id ~ '^[A-Za-z0-9_-]{1,64}$'),
  topic_title text NOT NULL DEFAULT '',
  resolved_at timestamptz,
  resolved_by uuid REFERENCES members(id) ON DELETE SET NULL,
  created_by uuid REFERENCES members(id) ON DELETE SET NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX mind_map_threads_map_idx ON mind_map_threads(map_id,topic_id);
CREATE TABLE mind_map_comments (
  id uuid PRIMARY KEY,
  thread_id uuid NOT NULL REFERENCES mind_map_threads(id) ON DELETE CASCADE,
  author_id uuid REFERENCES members(id) ON DELETE SET NULL,
  message text NOT NULL CHECK(length(message)<=5000),
  mentions uuid[] NOT NULL DEFAULT '{}',
  created_at timestamptz NOT NULL DEFAULT now(),
  edited_at timestamptz,
  removed_at timestamptz,
  removed_by uuid REFERENCES members(id) ON DELETE SET NULL
);
CREATE INDEX mind_map_comments_thread_idx ON mind_map_comments(thread_id,created_at);

-- Histórico persistente do desenho (independente de comentários, permissões e auditoria).
CREATE TABLE mind_map_revisions (
  id uuid PRIMARY KEY,
  map_id uuid NOT NULL REFERENCES mind_maps(id) ON DELETE CASCADE,
  revision integer NOT NULL,
  content jsonb NOT NULL,
  topic_count integer NOT NULL,
  kind text NOT NULL CHECK(kind IN ('auto','marco','pre_restauracao','restauracao')),
  label text NOT NULL DEFAULT '' CHECK(length(label)<=200),
  author_id uuid REFERENCES members(id) ON DELETE SET NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX mind_map_revisions_map_idx ON mind_map_revisions(map_id,created_at DESC);

-- Modelos salvos a partir de mapas (sem comentários, permissões nem arquivos).
CREATE TABLE mind_map_templates (
  id uuid PRIMARY KEY,
  name text NOT NULL CHECK(length(name) BETWEEN 1 AND 200),
  description text NOT NULL DEFAULT '' CHECK(length(description)<=5000),
  content jsonb NOT NULL,
  created_by uuid REFERENCES members(id) ON DELETE SET NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);

-- Notificações com destino próprio (ex.: o tópico mencionado de um mapa).
ALTER TABLE notifications ADD COLUMN link text CHECK(link IS NULL OR (length(link)<=500 AND link LIKE '/%' AND link NOT LIKE '//%'));

CREATE TRIGGER audit_changes AFTER INSERT OR UPDATE OR DELETE ON mind_maps FOR EACH ROW EXECUTE FUNCTION portal_audit_change();
CREATE TRIGGER audit_changes AFTER INSERT OR UPDATE OR DELETE ON mind_map_members FOR EACH ROW EXECUTE FUNCTION portal_audit_change();
CREATE TRIGGER audit_changes AFTER INSERT OR UPDATE OR DELETE ON mind_map_assets FOR EACH ROW EXECUTE FUNCTION portal_audit_change();
CREATE TRIGGER audit_changes AFTER INSERT OR UPDATE OR DELETE ON mind_map_threads FOR EACH ROW EXECUTE FUNCTION portal_audit_change();
CREATE TRIGGER audit_changes AFTER INSERT OR UPDATE OR DELETE ON mind_map_comments FOR EACH ROW EXECUTE FUNCTION portal_audit_change();
CREATE TRIGGER audit_changes AFTER INSERT OR DELETE ON mind_map_revisions FOR EACH ROW EXECUTE FUNCTION portal_audit_change();
CREATE TRIGGER audit_changes AFTER INSERT OR UPDATE OR DELETE ON mind_map_templates FOR EACH ROW EXECUTE FUNCTION portal_audit_change();
