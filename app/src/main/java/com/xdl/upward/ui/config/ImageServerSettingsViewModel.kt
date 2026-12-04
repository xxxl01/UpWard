package com.xdl.upward.ui.config

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.xdl.upward.data.local.AppDatabase
import com.xdl.upward.data.remote.ImageServerClient
import com.xdl.upward.data.remote.ImageServerConfig
import com.xdl.upward.data.repository.ConfigRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ImageServerSettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = ConfigRepository(AppDatabase.getInstance(application).configDao())

    private val _url = MutableStateFlow("")
    val url: StateFlow<String> = _url.asStateFlow()
    private val _source = MutableStateFlow("")
    val source: StateFlow<String> = _source.asStateFlow()
    private val _token = MutableStateFlow("")
    val token: StateFlow<String> = _token.asStateFlow()
    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message.asStateFlow()
    private val _testing = MutableStateFlow(false)
    val testing: StateFlow<Boolean> = _testing.asStateFlow()

    private var loaded = false

    fun load() {
        if (loaded) return
        loaded = true
        viewModelScope.launch {
            val config = ImageServerConfig.load(repository)
            _url.value = config.baseUrl
            _source.value = config.source
            _token.value = config.token
        }
    }

    fun updateUrl(value: String) { _url.value = value; _message.value = "" }
    fun updateSource(value: String) { _source.value = value; _message.value = "" }
    fun updateToken(value: String) { _token.value = value; _message.value = "" }

    private fun currentConfig() = ImageServerConfig(
        baseUrl = _url.value.trim().trimEnd('/'),
        source = _source.value.trim(),
        token = _token.value.trim()
    )

    // 三项都为空视为清除配置；否则必须填全，且地址是 http(s)
    private fun validate(config: ImageServerConfig): String? {
        if (config.baseUrl.isEmpty() && config.source.isEmpty() && config.token.isEmpty()) return null
        if (!config.baseUrl.startsWith("http://") && !config.baseUrl.startsWith("https://")) {
            return "服务器地址需以 http:// 或 https:// 开头"
        }
        if (config.source.isEmpty()) return "数据源不能为空"
        if (config.token.isEmpty()) return "API token 不能为空"
        return null
    }

    fun save(onSaved: () -> Unit) {
        val config = currentConfig()
        validate(config)?.let { _message.value = it; return }
        viewModelScope.launch {
            repository.setValue(ImageServerConfig.KEY_URL, config.baseUrl)
            repository.setValue(ImageServerConfig.KEY_SOURCE, config.source)
            repository.setValue(ImageServerConfig.KEY_TOKEN, config.token)
            onSaved()
        }
    }

    // 用当前输入（不必先保存）调用列表接口验证
    fun testConnection() {
        val config = currentConfig()
        validate(config)?.let { _message.value = it; return }
        if (!config.isConfigured) { _message.value = "请先填写完整配置"; return }
        viewModelScope.launch {
            _testing.value = true
            _message.value = try {
                val files = ImageServerClient(config).listFiles()
                "连接成功：数据源里共 ${files.size} 个文件。"
            } catch (e: Exception) {
                "连接失败：${e.message ?: "未知错误"}"
            }
            _testing.value = false
        }
    }
}
