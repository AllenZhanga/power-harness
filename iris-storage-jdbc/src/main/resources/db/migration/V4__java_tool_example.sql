CREATE TABLE iris_demo_ticket (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 operation_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 input_json LONGTEXT NOT NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 UNIQUE KEY uk_demo_operation(operation_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
