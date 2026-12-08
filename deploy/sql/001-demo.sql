CREATE TABLE IF NOT EXISTS demo_orders (
    id BIGINT PRIMARY KEY,
    order_no VARCHAR(64) NOT NULL,
    customer_mobile VARCHAR(32),
    amount DECIMAL(10, 2) NOT NULL,
    status VARCHAR(16) NOT NULL
);

INSERT INTO demo_orders (id, order_no, customer_mobile, amount, status)
VALUES (1, 'ORD-001', '13812345678', 299.50, 'PAID'),
       (2, 'ORD-002', '13912345678', 99.00, 'UNPAID')
ON DUPLICATE KEY UPDATE order_no = VALUES(order_no);
