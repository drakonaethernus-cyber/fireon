package eu.kanade.presentation.more.settings.translation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.reader.translate.FireonTranslatorPrefs

class FireonTranslatorSettingsScreen : Screen() {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        var apiKey by remember { mutableStateOf(FireonTranslatorPrefs.apiKey(context)) }
        var baseUrl by remember { mutableStateOf(FireonTranslatorPrefs.baseUrl(context)) }
        var model by remember { mutableStateOf(FireonTranslatorPrefs.model(context)) }
        var saved by remember { mutableStateOf(false) }
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        ) {
            Text("Tradutor de HQ e mangá", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            Text(
                "Traduz os balões da página dentro do leitor, desenhando o português no lugar do texto original. " +
                    "Idioma de destino: português. Para traduzir, abra uma página, toque e segure nela e escolha Traduzir página.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(20.dp))
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it; saved = false },
                label = { Text("Chave de API") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = model,
                onValueChange = { model = it; saved = false },
                label = { Text("Modelo") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it; saved = false },
                label = { Text("Endereço base da API") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = {
                    FireonTranslatorPrefs.save(context, apiKey, baseUrl, model)
                    saved = true
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Salvar") }
            if (saved) {
                Spacer(Modifier.height(12.dp))
                Text("Salvo. A chave fica só neste aparelho.", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
