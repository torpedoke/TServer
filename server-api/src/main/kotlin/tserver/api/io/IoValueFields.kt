@file:JvmName("IoValueFields")

package tserver.api.io

/** 必填 Record 字段；缺失或类型不匹配时明确报错，不用默认值掩盖错误。 */
private fun IoValue.requiredField(name: String): IoValue {
    require(this is IoValue.Record) { "Field '$name' requires an IoValue.Record" }
    return values[name] ?: throw IllegalArgumentException("Missing required field '$name'")
}

/** 读取必填文本字段；不自动转换数字、Bool 或 Null。 */
fun IoValue.requireText(name: String): String =
    (requiredField(name) as? IoValue.Text)?.value
        ?: throw IllegalArgumentException("Field '$name' must be Text")

/** 读取必填有限数值字段，不把非有限值或文本转换成合法数值。 */
fun IoValue.requireNumber(name: String): Double {
    val number = (requiredField(name) as? IoValue.Number)?.value
        ?: throw IllegalArgumentException("Field '$name' must be Number")
    require(number.isFinite()) { "Field '$name' must be a finite Number" }
    return number
}

/**
 * 读取可安全往返 Double 的整数，范围为 -(2^53-1)..(2^53-1)。
 * 拒绝小数和超出安全整数范围的值，不截断/饱和转换；更大的标识应显式使用文本编码。
 * 无法恢复数据进入 IoValue.Number 之前已经发生的精度损失。
 */
fun IoValue.requireLong(name: String): Long {
    val number = requireNumber(name)
    require(number in -9_007_199_254_740_991.0..9_007_199_254_740_991.0 && number % 1.0 == 0.0) {
        "Field '$name' must be an integer in the safe Double range"
    }
    return number.toLong()
}
