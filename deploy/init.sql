CREATE USER 'reader'@'%' IDENTIFIED BY 'local-reader';
CREATE DATABASE lab_order;
CREATE USER 'order_svc'@'%' IDENTIFIED BY 'demo-order';
CREATE TABLE lab_order.records (
    oid VARCHAR(24) PRIMARY KEY, channel VARCHAR(8) NOT NULL, state VARCHAR(32) NOT NULL,
    ref VARCHAR(40), trace CHAR(32) NOT NULL, created TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3),
    changed TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    INDEX by_time (created), INDEX by_trace(trace)
);
GRANT SELECT, INSERT, UPDATE ON lab_order.records TO 'order_svc'@'%';
CREATE VIEW lab_order.evidence AS SELECT oid,channel,state,IF(ref IS NULL,NULL,CONCAT('***',RIGHT(ref,4))) AS masked,trace,
    CAST(UNIX_TIMESTAMP(created)*1000 AS UNSIGNED) AS ts FROM lab_order.records;
GRANT SELECT ON lab_order.evidence TO 'reader'@'%';
CREATE DATABASE lab_payment;
CREATE USER 'payment_svc'@'%' IDENTIFIED BY 'demo-payment';
CREATE TABLE lab_payment.records (
    oid VARCHAR(24) PRIMARY KEY, channel VARCHAR(8) NOT NULL, state VARCHAR(32) NOT NULL,
    ref VARCHAR(40), trace CHAR(32) NOT NULL, created TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3),
    changed TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    INDEX by_time (created), INDEX by_trace(trace)
);
GRANT SELECT, INSERT, UPDATE ON lab_payment.records TO 'payment_svc'@'%';
CREATE VIEW lab_payment.evidence AS SELECT oid,channel,state,IF(ref IS NULL,NULL,CONCAT('***',RIGHT(ref,4))) AS masked,trace,
    CAST(UNIX_TIMESTAMP(created)*1000 AS UNSIGNED) AS ts FROM lab_payment.records;
GRANT SELECT ON lab_payment.evidence TO 'reader'@'%';
CREATE DATABASE lab_ticket;
CREATE USER 'ticket_svc'@'%' IDENTIFIED BY 'demo-ticket';
CREATE TABLE lab_ticket.records (
    oid VARCHAR(24) PRIMARY KEY, channel VARCHAR(8) NOT NULL, state VARCHAR(32) NOT NULL,
    ref VARCHAR(40), trace CHAR(32) NOT NULL, created TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3),
    changed TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    INDEX by_time (created), INDEX by_trace(trace)
);
GRANT SELECT, INSERT, UPDATE ON lab_ticket.records TO 'ticket_svc'@'%';
CREATE VIEW lab_ticket.evidence AS SELECT oid,channel,state,IF(ref IS NULL,NULL,CONCAT('***',RIGHT(ref,4))) AS masked,trace,
    CAST(UNIX_TIMESTAMP(created)*1000 AS UNSIGNED) AS ts FROM lab_ticket.records;
GRANT SELECT ON lab_ticket.evidence TO 'reader'@'%';
