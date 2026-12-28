package cn.ecom.pilot;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

/** mes-ai matrix-ai-platform/enums/permission/DataScopeEnum. 2 is reserved, not a selectable doc scope. */
enum DataScopeEnum {
    ALL(1, "全部数据权限"),
    DEPT_CUSTOM(2, "指定部门数据权限"),
    DEPT_ONLY(3, "本部门数据权限"),
    DEPT_AND_CHILD(4, "本部门及以下数据权限"),
    SELF(5, "仅本人数据权限");

    final int scope;
    final String label;
    DataScopeEnum(int scope,String label) { this.scope=scope; this.label=label; }
    @JsonValue public int getValue() { return scope; }
    static DataScopeEnum of(int scope) {
        return Arrays.stream(values()).filter(v->v.scope==scope).findFirst().orElseThrow(()->Store.bad("未知数据范围"));
    }
}
