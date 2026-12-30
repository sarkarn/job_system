-- The database the sample job loads customers into. Runs once, when the volume is first created.
CREATE USER shop PASSWORD 'shop';
CREATE DATABASE shop OWNER shop;
\connect shop shop
CREATE SCHEMA shop;
CREATE TABLE shop.customers (
    customer_id BIGINT PRIMARY KEY,
    name        TEXT NOT NULL,
    email       TEXT NOT NULL,
    city        TEXT
);
