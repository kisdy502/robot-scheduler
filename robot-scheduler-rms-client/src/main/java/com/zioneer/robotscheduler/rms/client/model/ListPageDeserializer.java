package com.zioneer.robotscheduler.rms.client.model;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 列表页双形态反序列化基类：RMS 契约的 data 既可能是 {field:[...]} 对象，也可能是直接数组
 * （对齐旧 toList 双兼容）。子类声明条目类型与包裹字段名。
 */
abstract class ListPageDeserializer<P, T> extends JsonDeserializer<P> {

    protected abstract P create(List<T> items);

    protected abstract Class<T> itemType();

    /** 包裹字段名（status/inventory 为 robots，管理列表为 list）。 */
    protected abstract String field();

    @Override
    public P deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        JsonNode node = parser.readValueAsTree();
        List<T> items = new ArrayList<>();
        if (node != null) {
            JsonNode array = node.isArray() ? node : node.get(field());
            if (array != null && array.isArray()) {
                for (JsonNode item : array) {
                    // 注意：不能用 context.readValue(item.traverse(...), type) / context.readTreeAsValue——
                    // 两者最终按"流式 parser"处理 TreeTraversingParser，不推进初始 token 时 BeanDeserializer
                    // 直接按 EOF 报 "Unexpected end-of-input"，甚至干扰外层 parser 状态。
                    // codec.treeToValue 走 ObjectMapper 顶层树转换（内存树 → bean，无流语义），最成熟路径。
                    items.add(parser.getCodec().treeToValue(item, itemType()));
                }
            }
        }
        return create(items);
    }
}
