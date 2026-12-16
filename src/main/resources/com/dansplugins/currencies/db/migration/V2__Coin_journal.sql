create table if not exists `currencies_purse_seq`(
    `player_id` varchar(36) primary key not null,
    `seq` bigint not null
);

create table if not exists `currencies_mint_op`(
    `op_id` varchar(36) primary key not null,
    `player_id` varchar(36) not null,
    `currency_id` varchar(36) not null,
    `amount` integer not null,
    `state` varchar(8) not null,
    `created` bigint not null
);

create index `currencies_mint_op_player` on `currencies_mint_op`(`player_id`, `state`);
