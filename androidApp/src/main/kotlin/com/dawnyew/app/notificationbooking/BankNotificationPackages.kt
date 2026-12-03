package com.dawnyew.app.notificationbooking

internal object BankNotificationPackages {
    // Exact Android distribution identities. The user separately confirms the installed signing certificates.
    val names = mapOf(
        "com.icbc" to "中国工商银行",
        "com.chinamworld.main" to "中国建设银行",
        "com.chinamworld.bocmbci" to "中国银行",
        "com.android.bankabc" to "中国农业银行",
        "cmb.pb" to "招商银行",
        "com.bankcomm.Bankcomm" to "交通银行",
        "com.cib.cibmb" to "兴业银行",
        "cn.com.spdb.mobilebank.per" to "上海浦东发展银行",
        "com.czbank.mbank" to "浙商银行",
    )

    fun issuerName(packageName: String): String? = names[packageName]
}
