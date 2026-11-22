package st.moe.mimoe.ui.components

import androidx.compose.foundation.layout.*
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
    onSubmit2Fa: (ticket: String) -> Unit,
    is2FaRequired: Boolean,
    isLoading: Boolean,
    errorMessage: String? = null
) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var ticket by remember { mutableStateOf("") }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .padding(24.dp)
                .fillMaxWidth()
        ) {
            Text(
                text = if (is2FaRequired) "小米通行证两步验证" else "小米账号登录绑定",
                style = MaterialTheme.typography.titleLarge
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (is2FaRequired) "请输入接收到的短信验证码完成绑定" else "登录以自动获取眼镜设备密钥，无需 Root",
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
                OutlinedTextField(
                    value = ticket,
                    onValueChange = { ticket = it },
                    label = { Text("6 位验证码") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            Button(
                onClick = {
                    if (is2FaRequired) onSubmit2Fa(ticket) else onLoginClick(username, password)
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
