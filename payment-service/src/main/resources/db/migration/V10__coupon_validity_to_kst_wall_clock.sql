UPDATE `coupons`
SET `valid_from` = `valid_from` - INTERVAL 9 HOUR,
    `valid_to` = `valid_to` - INTERVAL 9 HOUR,
    `version` = `version` + 1;
