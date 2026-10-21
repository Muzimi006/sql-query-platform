package com.example.sqlquery.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 批次子项的「前镜像 + 反向 SQL」留痕。
 *
 * <p>和 {@link SqlReviewUndo} 结构一致，主键换成子项 id ——
 * 一条子项只该有一笔留存：重投如果再写一行，就会变成"哪笔才算数"要靠时间戳猜。
 */
@Data
@TableName("sql_review_item_undo")
public class SqlReviewItemUndo {

    @TableId(type = IdType.INPUT)
    private Long itemId;

    /** 见 {@link com.example.sqlquery.domain.UndoStatus}。 */
    private String captureStatus;

    private String reason;

    private String tableName;

    private Integer rowCount;

    private String beforeJson;

    private String afterJson;

    private String inverseSql;

    private LocalDateTime createdAt;
}
