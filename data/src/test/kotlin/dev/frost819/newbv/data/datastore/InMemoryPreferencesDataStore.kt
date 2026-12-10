package dev.frost819.newbv.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 仅在内存中存储的 [DataStore]<[Preferences]> 测试替身。
 *
 * 用于单元测试中替代基于文件的 DataStore，避免在 Windows JVM 单元测试环境下因
 * `Build.VERSION.SDK_INT == 0` 退化到 `File.renameTo` 覆盖已存在文件失败及磁盘 I/O 导致的测试挂起与抖动。
 *
 * @param initialPreferences 初始偏好快照，默认为空偏好集
 */
internal class InMemoryPreferencesDataStore(
    initialPreferences: Preferences = emptyPreferences(),
) : DataStore<Preferences> {
    private val mutex = Mutex()
    private val state = MutableStateFlow(initialPreferences)

    /** 偏好快照流，每次 [updateData] 成功提交后发出最新值。 */
    override val data: Flow<Preferences> = state.asStateFlow()

    /**
     * 原子化读取并更新内存中的 [Preferences]。
     *
     * @param transform 基于当前快照生成新快照的挂起转换函数
     * @return 更新后的 [Preferences] 快照
     */
    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        mutex.withLock {
            val updated = transform(state.value)
            state.value = updated
            updated
        }
}
