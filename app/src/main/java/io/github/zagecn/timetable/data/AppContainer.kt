package io.github.zagecn.timetable.data

import android.content.Context

/**
 * 手写依赖容器（不引 DI 框架，减少第三方依赖与反射开销）。
 * 放在 Application 里，全进程唯一，保证 Keystore 密钥与 Mutex 只有一份。
 */
class AppContainer(context: Context) {

    private val appContext: Context = context.applicationContext
    private val crypto = CryptoBox()

    val scheduleStore: ScheduleStore = EncryptedFileScheduleStore(appContext, crypto)
    val settingsStore: SettingsStore = SettingsStore(appContext, crypto)

    val repository: ScheduleRepository = ScheduleRepository(scheduleStore, settingsStore)
    val exportManager: ScheduleExportManager = ScheduleExportManager(appContext)
    val importManager: ScheduleImportManager = ScheduleImportManager(appContext)
}
