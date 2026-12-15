CREATE TABLE `iris_model_credential` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `config_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `ciphertext` text CHARACTER SET ascii NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  CONSTRAINT `fk_model_credential_config` FOREIGN KEY (`config_id`) REFERENCES `iris_config` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
