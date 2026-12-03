-- =====================================================================
--  END-TO-END ENCRYPTED STATUS (Sender Keys)
--
--  The server never sees status content. Each status is ONE ciphertext
--  (a Signal SenderKeyMessage, base64) written once by the poster's phone,
--  plus the audience the phone chose from its privacy settings.
--  The server only:
--    * keeps the audience to people in the poster's own contacts (contact_edges),
--    * hands the ciphertext to those people for 24 hours,
--    * records who viewed it (only the poster can ask for that list).
--  Decryption keys never pass through here in readable form: they travel as
--  ordinary 1:1 Signal messages (msg_type 'status_key').
--
--  Flyway is disabled in App.java, so run this once by hand:
--    mysql -u stream -p xmpp < V2__encrypted_status.sql
--  Safe to re-run (IF NOT EXISTS).
-- =====================================================================

CREATE TABLE IF NOT EXISTS status_posts (
  status_id      CHAR(36)     NOT NULL,             -- UUID chosen by the poster, bound inside the ciphertext
  owner_user_id  VARCHAR(32)  NOT NULL,
  ciphertext     MEDIUMTEXT   NOT NULL,             -- base64 SenderKeyMessage; opaque to the server
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  expires_at     DATETIME(3)  NOT NULL,
  deleted_at     DATETIME(3)  NULL DEFAULT NULL,
  PRIMARY KEY (status_id),
  KEY idx_status_owner (owner_user_id, expires_at),
  KEY idx_status_expiry (expires_at),
  CONSTRAINT fk_status_owner FOREIGN KEY (owner_user_id) REFERENCES users (user_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS status_audience (
  status_id       CHAR(36)    NOT NULL,
  viewer_user_id  VARCHAR(32) NOT NULL,
  viewed_at       DATETIME(3) NULL DEFAULT NULL,
  PRIMARY KEY (status_id, viewer_user_id),
  KEY idx_audience_viewer (viewer_user_id),
  CONSTRAINT fk_audience_status FOREIGN KEY (status_id) REFERENCES status_posts (status_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
