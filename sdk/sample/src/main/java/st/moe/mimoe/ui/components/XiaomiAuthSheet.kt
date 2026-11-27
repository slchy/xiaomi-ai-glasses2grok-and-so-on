package st.moe.mimoe.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun XiaomiAuthSheet(
    onDismiss: () -> Unit,
    onLoginClick: (user: String, pass: String) -> Unit,
    onSubmit2Fa: (ticket: String, viaEmail: Boolean) -> Unit,
    onRequest2FaCode: (viaEmail: Boolean) -> Unit,
    is2FaRequired: Boolean,
    isLoading: Boolean,
    modifier: Modifier = Modifier,
    challengeEmailAvailable: Boolean = false,
    challengeSmsAvailable: Boolean = false,
    challengeViaEmail: Boolean = false,
    errorMessage: String? = null,
    isLoggedIn: Boolean = false,
) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var ticket by remember { mutableStateOf("") }
    // 只有用户亲手提交过才自动收起：重开弹窗切账号时不能被 isLoggedIn 立刻关掉
    var submitted by remember { mutableStateOf(false) }
    // 还要真的见过一次 loading，避免提交当帧 isLoggedIn 已经为 true 就误收起
    var sawLoading by remember { mutableStateOf(false) }

    LaunchedEffect(submitted, isLoading) {
        if (submitted && isLoading) sawLoading = true
    }

    LaunchedEffect(sawLoading, isLoggedIn, is2FaRequired, isLoading, errorMessage) {
        if (sawLoading && !isLoading && isLoggedIn && !is2FaRequired && errorMessage == null) {
            onDismiss()
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(24.dp)
        ) {
            Text(
                text = if (is2FaRequired) "小米通行证两步验证" else "小米账号登录绑定",
                style = MaterialTheme.typography.titleLarge
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (is2FaRequired) {
                    if (challengeViaEmail) "请输入邮箱收到的验证码完成绑定" else "请输入短信收到的验证码完成绑定"
                } else {
                    "登录以自动获取眼镜设备密钥，无需 Root"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            errorMessage?.let {
                Spacer(modifier = Modifier.height(10.dp))
                Text(text = "错误: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            Spacer(modifier = Modifier.height(16.dp))

            if (!is2FaRequired) {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("小米账号 / 手机号 / 邮箱") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            } else {
                if (challengeEmailAvailable && challengeSmsAvailable) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !challengeViaEmail,
                            onClick = { if (challengeViaEmail) onRequest2FaCode(false) },
                            enabled = !isLoading,
                            label = { Text("短信验证") }
                        )
                        FilterChip(
                            selected = challengeViaEmail,
                            onClick = { if (!challengeViaEmail) onRequest2FaCode(true) },
                            enabled = !isLoading,
                            label = { Text("邮箱验证") }
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                }
                OutlinedTextField(
                    value = ticket,
                    onValueChange = { ticket = it },
                    label = { Text("6 位验证码") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    // 重发/切换通道不置 submitted：只换一条验证码，弹窗不能因此自动收起
                    TextButton(
                        onClick = { onRequest2FaCode(challengeViaEmail) },
                        enabled = !isLoading
                    ) {
                        Text("重新发送验证码", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Button(
                onClick = {
                    submitted = true
                    sawLoading = false
                    if (is2FaRequired) onSubmit2Fa(ticket, challengeViaEmail) else onLoginClick(username, password)
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !isLoading && ((!is2FaRequired && username.isNotBlank() && password.isNotBlank()) || (is2FaRequired && ticket.isNotBlank()))
            ) {
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Text(if (is2FaRequired) "验证并绑定" else "安全登录并自动发现眼镜")
                }
            }
            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}
