package app.ft.carlife

import java.security.MessageDigest

/**
 * Answers a head unit's CarLife sign-in check (HU_AUTHEN_REQUEST).
 *
 * Head units such as SAIC's Roewe send "2.0;" followed by a token, usually their clock time. Baidu's
 * CarLife app answers with the MD5 of "CARLIFE" + brand + model + sdk + token as lowercase hex, where
 * brand, model and sdk are exactly the values the phone sent in MD_INFO, and the car checks the same sum.
 * Other checks are signed with Baidu's private key, which FT does not have.
 */
object CarLifeAuth {
    /** True when [random] is the "2.0;<token>" form that [answer] can sign. */
    fun isV2(random: String): Boolean {
        val parts = random.split(';')
        return parts.size >= 2 && parts[0] == "2.0" && parts[1].isNotEmpty()
    }

    /** The reply to a "2.0;<token>" check from a phone that sent [brand], [model] and [sdk] in MD_INFO. */
    fun answer(random: String, brand: String, model: String, sdk: String): String {
        val token = random.split(';')[1]
        return MessageDigest.getInstance("MD5").digest("CARLIFE$brand$model$sdk$token".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
