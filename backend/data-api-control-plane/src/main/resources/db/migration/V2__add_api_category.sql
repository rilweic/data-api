-- V2: Add API Marketplace Categories (api_category table + data_api.category column)

ALTER TABLE data_api
    ADD COLUMN category VARCHAR(64) NOT NULL DEFAULT '未分类' AFTER description,
    ADD KEY idx_data_api_category (category);

CREATE TABLE api_category (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name        VARCHAR(64)  NOT NULL,
    description VARCHAR(256) NULL,
    sort_order  INT          NOT NULL DEFAULT 100,
    created_by  BIGINT       NULL,
    created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    deleted     TINYINT(1)   NOT NULL DEFAULT 0,
    UNIQUE KEY uk_api_category_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT INTO api_category (name, description, sort_order) VALUES
    ('订单交易', '订单、交易流水、履约与物流相关数据服务', 10),
    ('用户会员', '用户画像、会员等级、账户与组织信息查询', 20),
    ('商品库存', '商品目录、SKU 价格、库存与供应链数据', 30),
    ('财务结算', '账单、对账、发票与营收结算数据', 40),
    ('风控安全', '反欺诈、信用评估、黑白名单与安全审计', 50),
    ('运营分析', '指标看板、渠道转化、营销活动与报表汇总', 60),
    ('基础数据', '省市区字典、公共编码与通用主数据', 70);
