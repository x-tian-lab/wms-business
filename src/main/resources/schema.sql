CREATE TABLE IF NOT EXISTS app_role (
 code VARCHAR(20) PRIMARY KEY,
 name VARCHAR(100) NOT NULL,
 active BOOLEAN NOT NULL DEFAULT TRUE
);
CREATE TABLE IF NOT EXISTS role_permission (
 role_code VARCHAR(20) NOT NULL,
 permission_key VARCHAR(60) NOT NULL,
 PRIMARY KEY(role_code, permission_key),
 CONSTRAINT fk_role_perm_role FOREIGN KEY (role_code) REFERENCES app_role(code) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS app_user (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 username VARCHAR(80) NOT NULL UNIQUE,
 password_hash VARCHAR(100) NOT NULL,
 role VARCHAR(20) NOT NULL
);
CREATE TABLE IF NOT EXISTS revoked_token (
 jti VARCHAR(80) PRIMARY KEY,
 expires_at BIGINT NOT NULL
);
CREATE TABLE IF NOT EXISTS app_menu (
 id VARCHAR(30) PRIMARY KEY,
 label VARCHAR(100) NOT NULL,
 permission_key VARCHAR(60) NOT NULL,
 sort_order INT NOT NULL,
 active BOOLEAN NOT NULL DEFAULT TRUE
);
CREATE TABLE IF NOT EXISTS master_record (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 kind VARCHAR(30) NOT NULL,
 code VARCHAR(80) NOT NULL,
 name VARCHAR(200) NOT NULL,
 parent_id BIGINT NULL,
 properties TEXT NOT NULL,
 active BOOLEAN NOT NULL DEFAULT TRUE,
 UNIQUE(kind, code)
);
CREATE TABLE IF NOT EXISTS inventory_lock (
 lock_key VARCHAR(64) PRIMARY KEY
);
CREATE TABLE IF NOT EXISTS document_request (
 user_id BIGINT NOT NULL,
 request_key VARCHAR(120) NOT NULL,
 payload_hash VARCHAR(64) NOT NULL,
 document_id BIGINT NULL,
 created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(user_id, request_key)
);
CREATE TABLE IF NOT EXISTS document_sequence (
 kind VARCHAR(20) NOT NULL,
 day_key VARCHAR(8) NOT NULL,
 next_value BIGINT NOT NULL,
 PRIMARY KEY(kind, day_key)
);
CREATE TABLE IF NOT EXISTS inventory (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 product_id BIGINT NOT NULL,
 location_id BIGINT NOT NULL,
 batch VARCHAR(80) NOT NULL DEFAULT '',
 quantity DECIMAL(18,3) NOT NULL DEFAULT 0,
 frozen DECIMAL(18,3) NOT NULL DEFAULT 0,
 production_date DATE NULL,
 expiry_date DATE NULL,
 UNIQUE(product_id, location_id, batch),
 CONSTRAINT fk_inv_product FOREIGN KEY (product_id) REFERENCES master_record(id),
 CONSTRAINT fk_inv_location FOREIGN KEY (location_id) REFERENCES master_record(id),
 CHECK (quantity >= 0),
 CHECK (frozen >= 0),
 CHECK (frozen <= quantity)
);
CREATE TABLE IF NOT EXISTS warehouse_document (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 number VARCHAR(80) NOT NULL UNIQUE,
 kind VARCHAR(20) NOT NULL,
 status VARCHAR(20) NOT NULL,
 note VARCHAR(1000) NOT NULL,
 created_by BIGINT NOT NULL,
 created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
 approved_by BIGINT NULL,
 approved_at DATETIME NULL,
 partner_id BIGINT NULL,
 warehouse_id BIGINT NULL,
 business_type VARCHAR(30) NOT NULL DEFAULT 'OTHER'
);
CREATE TABLE IF NOT EXISTS document_line (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 document_id BIGINT NOT NULL,
 product_id BIGINT NOT NULL,
 location_id BIGINT NOT NULL,
 target_location_id BIGINT NULL,
 batch VARCHAR(80) NOT NULL,
 quantity DECIMAL(18,3) NOT NULL,
 unit_price DECIMAL(18,4) NOT NULL DEFAULT 0,
 production_date DATE NULL,
 expiry_date DATE NULL,
 CONSTRAINT fk_line_doc FOREIGN KEY (document_id) REFERENCES warehouse_document(id),
 CONSTRAINT fk_line_product FOREIGN KEY (product_id) REFERENCES master_record(id),
 CONSTRAINT fk_line_location FOREIGN KEY (location_id) REFERENCES master_record(id),
 CONSTRAINT fk_line_target FOREIGN KEY (target_location_id) REFERENCES master_record(id)
);
CREATE TABLE IF NOT EXISTS stock_event (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 document_id BIGINT NOT NULL,
 product_id BIGINT NOT NULL,
 location_id BIGINT NOT NULL,
 batch VARCHAR(80) NOT NULL,
 quantity_delta DECIMAL(18,3) NOT NULL,
 frozen_delta DECIMAL(18,3) NOT NULL,
 balance DECIMAL(18,3) NOT NULL,
 created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
 CONSTRAINT fk_event_doc FOREIGN KEY (document_id) REFERENCES warehouse_document(id),
 CONSTRAINT fk_event_product FOREIGN KEY (product_id) REFERENCES master_record(id),
 CONSTRAINT fk_event_location FOREIGN KEY (location_id) REFERENCES master_record(id)
);
