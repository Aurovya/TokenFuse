ALTER TABLE notification_record
  ADD COLUMN dispatch_id VARCHAR(101) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL,
  ADD UNIQUE INDEX uk_notification_dispatch (dispatch_id);
