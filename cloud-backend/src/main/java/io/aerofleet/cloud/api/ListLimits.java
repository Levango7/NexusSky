package io.aerofleet.cloud.api;

/**
 * 列表端点统一上限：避免缺省查询把整表读进堆。
 * <p>
 * 只约束 HTTP 列表接口；启动恢复、内部遍历等场景不走这里。
 */
public final class ListLimits {

    /** 未传 limit 时的默认返回条数。 */
    public static final int DEFAULT = 200;

    /** 单次请求最多返回条数。 */
    public static final int MAX = 2000;

    private ListLimits() {
    }

    /** null/<=0 用默认值，超过上限截到上限。 */
    public static int clamp(Integer requested) {
        if (requested == null || requested <= 0) {
            return DEFAULT;
        }
        return Math.min(requested, MAX);
    }
}
