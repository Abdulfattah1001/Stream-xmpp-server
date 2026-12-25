-- The tables of this server that nothing else makes. Accounts, devices, keys and sessions are the Message API's:
-- run its migrations first (npm run migrate). On a database that already has these, nothing happens.

CREATE TABLE IF NOT EXISTS `audit_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `event_type` varchar(64) NOT NULL,
  `user_id` varchar(32) DEFAULT NULL,
  `details` json DEFAULT NULL,
  `ip_address` varchar(45) DEFAULT NULL,
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_audit_user` (`user_id`,`created_at`),
  KEY `idx_audit_type` (`event_type`,`created_at`),
  CONSTRAINT `fk_audit_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `bots` (
  `id` bigint unsigned NOT NULL AUTO_INCREMENT,
  `bot_id` varchar(20) NOT NULL,
  `bot_name` varchar(32) NOT NULL,
  `jid` varchar(255) NOT NULL,
  `display_name` varchar(100) DEFAULT NULL,
  `description` varchar(500) DEFAULT NULL,
  `webhook_url` varchar(500) DEFAULT NULL,
  `webhook_secret_hash` varchar(64) DEFAULT NULL,
  `api_key_hash` varchar(64) NOT NULL,
  `api_secret_hash` varchar(64) NOT NULL,
  `active` tinyint(1) NOT NULL DEFAULT '1',
  `is_admin` tinyint(1) NOT NULL DEFAULT '0',
  `last_active` timestamp NULL DEFAULT NULL,
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `bot_id` (`bot_id`),
  UNIQUE KEY `bot_name` (`bot_name`),
  UNIQUE KEY `jid` (`jid`),
  UNIQUE KEY `api_key_hash` (`api_key_hash`),
  KEY `idx_bots_api_key` (`api_key_hash`),
  KEY `idx_bots_jid` (`jid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `call_records` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `call_id` char(36) NOT NULL DEFAULT (uuid()),
  `twilio_room_sid` varchar(64) DEFAULT NULL,
  `caller_user_id` varchar(32) NOT NULL,
  `callee_user_id` varchar(32) NOT NULL,
  `call_type` varchar(20) NOT NULL,
  `state` varchar(20) NOT NULL DEFAULT 'ringing',
  `started_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `accepted_at` timestamp NULL DEFAULT NULL,
  `ended_at` timestamp NULL DEFAULT NULL,
  `duration_seconds` int DEFAULT NULL,
  `end_reason` varchar(30) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `call_id` (`call_id`),
  UNIQUE KEY `twilio_room_sid` (`twilio_room_sid`),
  KEY `fk_caller` (`caller_user_id`),
  KEY `fk_callee` (`callee_user_id`),
  CONSTRAINT `fk_callee` FOREIGN KEY (`callee_user_id`) REFERENCES `users` (`user_id`),
  CONSTRAINT `fk_caller` FOREIGN KEY (`caller_user_id`) REFERENCES `users` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `chat_groups` (
  `group_id` varchar(64) NOT NULL,
  `name` varchar(255) NOT NULL,
  `description` text,
  `creator_id` varchar(255) NOT NULL,
  `invite_token` varchar(64) DEFAULT NULL,
  `created_at` timestamp NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` timestamp NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`group_id`),
  UNIQUE KEY `invite_token` (`invite_token`),
  KEY `idx_invite_token` (`invite_token`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `collaborative_notes` (
  `id` bigint unsigned NOT NULL AUTO_INCREMENT,
  `note_id` char(36) NOT NULL DEFAULT (uuid()),
  `creator_user_id` varchar(32) NOT NULL,
  `conversation_jid` varchar(255) NOT NULL,
  `title` varchar(100) NOT NULL,
  `content` text NOT NULL,
  `revision` int NOT NULL DEFAULT '0',
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `deleted_at` timestamp NULL DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_note_id` (`note_id`),
  KEY `fk_collaborative_notes_creator` (`creator_user_id`),
  CONSTRAINT `fk_collaborative_notes_creator` FOREIGN KEY (`creator_user_id`) REFERENCES `users` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `contacts_relationships` (
  `owner_uid` varchar(32) NOT NULL,
  `contact_uid` varchar(32) NOT NULL,
  `created_at` timestamp NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` timestamp NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`owner_uid`,`contact_uid`),
  KEY `fk_contacts_contact` (`contact_uid`),
  CONSTRAINT `fk_contacts_contact` FOREIGN KEY (`contact_uid`) REFERENCES `users` (`user_id`) ON DELETE CASCADE,
  CONSTRAINT `fk_contacts_owner` FOREIGN KEY (`owner_uid`) REFERENCES `users` (`user_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `events` (
  `event_id` char(26) NOT NULL,
  `event_category` enum('chat','groupchat','system') NOT NULL,
  `event_type` varchar(30) NOT NULL,
  `group_id` char(36) DEFAULT NULL,
  `sender_id` varchar(32) NOT NULL,
  `recipient_id` varchar(32) DEFAULT NULL,
  `sender_jid` varchar(255) DEFAULT NULL,
  `group_version` int DEFAULT NULL,
  `epoch` int DEFAULT NULL,
  `iv` varchar(64) NOT NULL,
  `encrypted_content` text NOT NULL,
  `encrypted_metadata` text,
  `reply_to_event_id` char(26) DEFAULT NULL,
  `media_storage_key` varchar(500) DEFAULT NULL,
  `mime_type` varchar(100) DEFAULT NULL,
  `file_size_bytes` bigint unsigned DEFAULT NULL,
  `created_at` timestamp(6) NULL DEFAULT CURRENT_TIMESTAMP(6),
  `expires_at` timestamp(6) NULL DEFAULT NULL,
  `event_ref_id` varchar(255) DEFAULT NULL,
  PRIMARY KEY (`event_id`),
  KEY `idx_events_group_stream` (`group_id`,`event_id`),
  KEY `idx_events_expiry` (`expires_at`),
  KEY `idx_events_direct_stream` (`event_category`,`recipient_id`,`event_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `group_invite_links` (
  `id` bigint unsigned NOT NULL AUTO_INCREMENT,
  `link_token` varchar(64) NOT NULL,
  `group_id` char(36) NOT NULL,
  `created_by_user_id` varchar(32) NOT NULL,
  `revoked` tinyint(1) NOT NULL DEFAULT '0',
  `use_count` int unsigned NOT NULL DEFAULT '0',
  `created_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `revoked_at` timestamp(6) NULL DEFAULT NULL,
  `revoked_by_user_id` varchar(32) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `link_token` (`link_token`),
  KEY `idx_links_group` (`group_id`,`revoked`),
  CONSTRAINT `fk_links_group` FOREIGN KEY (`group_id`) REFERENCES `groups` (`group_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `group_presence` (
  `from_id` varchar(64) NOT NULL,
  `to_id` varchar(64) NOT NULL,
  `affiliation` varchar(125) NOT NULL,
  `jid` varchar(64) NOT NULL,
  `role` varchar(64) NOT NULL,
  `self_status` int NOT NULL DEFAULT '0'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `group_settings` (
  `group_id` char(36) NOT NULL,
  `only_admins_can_send` tinyint(1) NOT NULL DEFAULT '0',
  `only_admins_can_edit_info` tinyint(1) NOT NULL DEFAULT '1',
  `only_admins_can_add` tinyint(1) NOT NULL DEFAULT '0',
  `disappearing_seconds` int unsigned NOT NULL DEFAULT '0',
  `approval_required` tinyint(1) NOT NULL DEFAULT '0',
  `updated_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  `updated_by_user_id` varchar(32) DEFAULT NULL,
  PRIMARY KEY (`group_id`),
  CONSTRAINT `fk_settings_group` FOREIGN KEY (`group_id`) REFERENCES `groups` (`group_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `group_state_events` (
  `id` bigint unsigned NOT NULL AUTO_INCREMENT,
  `event_id` char(36) NOT NULL,
  `group_id` char(36) NOT NULL,
  `state_version` bigint unsigned NOT NULL,
  `event_type` varchar(40) NOT NULL,
  `actor_user_id` varchar(32) DEFAULT NULL,
  `target_user_id` varchar(32) DEFAULT NULL,
  `payload` json NOT NULL,
  `created_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  UNIQUE KEY `event_id` (`event_id`),
  UNIQUE KEY `uq_group_version` (`group_id`,`state_version`),
  KEY `idx_events_type` (`event_type`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `message_queue` (
  `seq` bigint NOT NULL AUTO_INCREMENT,
  `message_id` varchar(80) NOT NULL,
  `to_user_id` varchar(32) NOT NULL,
  `from_user_id` varchar(32) NOT NULL,
  `kind` varchar(32) NOT NULL,
  `payload` mediumtext NOT NULL,
  `status` enum('pending','sent') NOT NULL DEFAULT 'pending',
  `sent_session_id` varchar(64) DEFAULT NULL,
  `attempts` int NOT NULL DEFAULT '0',
  `created_at` timestamp(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `expires_at` timestamp NOT NULL,
  `to_device` int NOT NULL DEFAULT '1',
  PRIMARY KEY (`seq`),
  UNIQUE KEY `uq_msg` (`to_user_id`,`message_id`,`kind`),
  KEY `idx_deliver` (`to_user_id`,`status`,`seq`),
  KEY `idx_session` (`sent_session_id`),
  KEY `idx_expiry` (`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `note_metadata` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `note_id` char(36) NOT NULL DEFAULT (uuid()),
  `conversation_jid` varchar(255) NOT NULL,
  `title` varchar(200) DEFAULT NULL,
  `creator_user_id` varchar(32) NOT NULL,
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `deleted_at` timestamp NULL DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_note_metadata_note_id` (`note_id`),
  KEY `fk_note_metadata_creator` (`creator_user_id`),
  KEY `idx_note_meta_conv` (`conversation_jid`,`deleted_at`),
  CONSTRAINT `fk_note_metadata_creator` FOREIGN KEY (`creator_user_id`) REFERENCES `users` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `note_operations` (
  `id` bigint unsigned NOT NULL AUTO_INCREMENT,
  `note_id` char(36) NOT NULL,
  `revision` int NOT NULL,
  `op_type` varchar(20) NOT NULL,
  `position` int NOT NULL,
  `text` text,
  `length` int NOT NULL DEFAULT '0',
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_note_revision` (`note_id`,`revision`),
  KEY `idx_note_operations_note` (`note_id`),
  KEY `idx_note_operations_revision` (`note_id`,`revision`),
  KEY `idx_note_ops` (`note_id`,`revision`),
  CONSTRAINT `fk_note_operations_note` FOREIGN KEY (`note_id`) REFERENCES `collaborative_notes` (`note_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `note_participants` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `note_id` char(36) NOT NULL,
  `user_id` varchar(32) NOT NULL,
  `joined_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_note_participant` (`note_id`,`user_id`),
  KEY `fk_note_participants_user` (`user_id`),
  KEY `idx_note_participants` (`note_id`),
  CONSTRAINT `fk_note_participants_note` FOREIGN KEY (`note_id`) REFERENCES `note_metadata` (`note_id`) ON DELETE CASCADE,
  CONSTRAINT `fk_note_participants_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `note_pending_ops` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `note_id` char(36) NOT NULL,
  `recipient_user_id` varchar(32) NOT NULL,
  `op_payload` text NOT NULL,
  `sender_jid` varchar(255) NOT NULL,
  `lamport_clock` bigint NOT NULL,
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `expires_at` timestamp NOT NULL DEFAULT ((now() + interval 30 day)),
  PRIMARY KEY (`id`),
  KEY `fk_note_pending_note` (`note_id`),
  KEY `idx_note_pending_recipient` (`recipient_user_id`,`note_id`,`lamport_clock`),
  KEY `idx_note_pending_expires` (`expires_at`),
  CONSTRAINT `fk_note_pending_note` FOREIGN KEY (`note_id`) REFERENCES `note_metadata` (`note_id`) ON DELETE CASCADE,
  CONSTRAINT `fk_note_pending_user` FOREIGN KEY (`recipient_user_id`) REFERENCES `users` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `offline_mail_box` (
  `recipient_id` varchar(128) NOT NULL,
  `sender_id` varchar(128) NOT NULL,
  `event_type` varchar(64) NOT NULL,
  `created_at` timestamp NULL DEFAULT CURRENT_TIMESTAMP,
  `payload` json NOT NULL,
  PRIMARY KEY (`recipient_id`,`sender_id`,`event_type`),
  KEY `idx_offline_mailbox_recipient` (`recipient_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `offline_messages` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `message_id` varchar(64) NOT NULL,
  `group_id` varchar(40) DEFAULT NULL,
  `from_user_id` varchar(20) NOT NULL,
  `to_user_id` varchar(20) NOT NULL,
  `message_type` varchar(20) NOT NULL,
  `encrypted_content` text NOT NULL,
  `encrypted_metadata` text,
  `media_storage_key` varchar(255) DEFAULT NULL,
  `mime_type` varchar(100) DEFAULT NULL,
  `file_size_bytes` bigint DEFAULT '0',
  `reply_to_message_id` varchar(64) DEFAULT NULL,
  `status` enum('pending','delivered','failed') DEFAULT 'pending',
  `was_offline` tinyint(1) DEFAULT '1',
  `created_at` timestamp NULL DEFAULT CURRENT_TIMESTAMP,
  `expires_at` timestamp NULL DEFAULT NULL,
  `system_event_type` varchar(50) DEFAULT NULL,
  `system_actor` varchar(20) DEFAULT NULL,
  `system_subject` varchar(20) DEFAULT NULL,
  `system_source` varchar(30) DEFAULT NULL,
  `type` varchar(20) NOT NULL DEFAULT 'chat',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_message_id` (`message_id`),
  KEY `idx_to_user_status` (`to_user_id`,`status`),
  KEY `idx_from_user` (`from_user_id`),
  KEY `idx_created_at` (`created_at`),
  CONSTRAINT `fk_offline_from_user` FOREIGN KEY (`from_user_id`) REFERENCES `users` (`user_id`),
  CONSTRAINT `fk_offline_to_user` FOREIGN KEY (`to_user_id`) REFERENCES `users` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `pending_receipts` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `from_uid` varchar(255) NOT NULL,
  `to_uid` varchar(32) NOT NULL,
  `message_id` varchar(255) NOT NULL,
  `receipt_type` enum('received','displayed','server_received') NOT NULL,
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_pending_receipts_user` (`to_uid`),
  CONSTRAINT `pending_receipts_ibfk_1` FOREIGN KEY (`to_uid`) REFERENCES `users` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `phonebook_uploads` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `user_id` varchar(32) NOT NULL,
  `phone_hash` varchar(64) NOT NULL,
  `contact_name` varchar(100) DEFAULT NULL,
  `uploaded_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_user_phone` (`user_id`,`phone_hash`),
  KEY `idx_phonebook_user` (`user_id`),
  KEY `idx_phonebook_hash` (`phone_hash`),
  CONSTRAINT `fk_phonebook_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`user_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `roster_items` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `owner_user_id` varchar(32) NOT NULL,
  `contact_user_id` varchar(32) DEFAULT NULL,
  `contact_jid` varchar(255) DEFAULT NULL,
  `nickname` varchar(100) DEFAULT NULL,
  `subscription` varchar(10) NOT NULL DEFAULT 'none',
  `ask` varchar(20) DEFAULT NULL,
  `blocked` tinyint(1) NOT NULL DEFAULT '0',
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uniq_owner_contact` (`owner_user_id`,`contact_user_id`),
  KEY `idx_roster_owner` (`owner_user_id`),
  KEY `idx_roster_contact` (`contact_user_id`),
  KEY `idx_roster_jid` (`contact_jid`),
  CONSTRAINT `fk_roster_contact` FOREIGN KEY (`contact_user_id`) REFERENCES `users` (`user_id`) ON DELETE SET NULL,
  CONSTRAINT `fk_roster_owner` FOREIGN KEY (`owner_user_id`) REFERENCES `users` (`user_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `scheduled_messages` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `message_id` char(36) NOT NULL DEFAULT (uuid()),
  `from_user_id` varchar(32) NOT NULL,
  `to_jid` varchar(255) NOT NULL,
  `message_type` varchar(20) NOT NULL DEFAULT 'text',
  `encrypted_content` text NOT NULL,
  `iv` varchar(32) NOT NULL,
  `media_storage_key` varchar(500) DEFAULT NULL,
  `mime_type` varchar(100) DEFAULT NULL,
  `scheduled_for` timestamp NOT NULL,
  `sent_at` timestamp NULL DEFAULT NULL,
  `cancelled_at` timestamp NULL DEFAULT NULL,
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `message_id` (`message_id`),
  KEY `fk_user` (`from_user_id`),
  CONSTRAINT `fk_user` FOREIGN KEY (`from_user_id`) REFERENCES `users` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `session_tokens` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `session_id` varchar(255) NOT NULL DEFAULT '',
  `user_id` varchar(32) NOT NULL,
  `token_hash` varchar(64) NOT NULL,
  `device_label` varchar(255) DEFAULT NULL,
  `device_id` varchar(255) NOT NULL DEFAULT '',
  `push_token` varchar(500) DEFAULT NULL,
  `platform` varchar(20) DEFAULT NULL,
  `app_version` varchar(20) DEFAULT NULL,
  `expires_at` datetime DEFAULT NULL,
  `last_used_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `created_from_ip` varchar(45) DEFAULT NULL,
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `revoked_at` timestamp NULL DEFAULT NULL,
  `revoked_reason` varchar(100) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `token_hash` (`token_hash`),
  KEY `idx_session_tokens_user_id` (`user_id`),
  KEY `idx_session_tokens_hash` (`token_hash`),
  KEY `idx_session_tokens_expires` (`expires_at`,`revoked_at`),
  KEY `idx_session_tokens_push` (`push_token`,`revoked_at`),
  CONSTRAINT `fk_session_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`user_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `sm_sessions` (
  `sm_id` varchar(64) NOT NULL,
  `user_id` varchar(32) NOT NULL,
  `unacked_stanzas` json DEFAULT NULL,
  `client_acked` bigint NOT NULL DEFAULT '0',
  `server_sent` bigint NOT NULL DEFAULT '0',
  `expires_at` timestamp NOT NULL,
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`sm_id`),
  KEY `idx_sm_user` (`user_id`),
  CONSTRAINT `fk_sm_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`user_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `verified_accounts` (
  `id` bigint unsigned NOT NULL AUTO_INCREMENT,
  `user_id` varchar(32) NOT NULL,
  `verification_type` varchar(20) NOT NULL,
  `verification_text` varchar(200) DEFAULT NULL,
  `granted_by` varchar(32) DEFAULT NULL,
  `granted_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `revoked_at` timestamp NULL DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_verified_user` (`user_id`),
  KEY `fk_verified_accounts_granted_by` (`granted_by`),
  KEY `idx_verified_user` (`user_id`,`revoked_at`),
  CONSTRAINT `fk_verified_accounts_granted_by` FOREIGN KEY (`granted_by`) REFERENCES `users` (`user_id`),
  CONSTRAINT `fk_verified_accounts_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`user_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
