package eu.kanade.presentation.more.settings.translation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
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
import android.widget.Toast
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
            Icon(
                imageVector = Icons.Outlined.AutoAwesome,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(12.dp))
            Text("Tradutor de HQ e mangá", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            Text(
                "Lê os balões da página, traduz com IA para português brasileiro natural e desenha " +
                    "a tradução no lugar do texto original, do tamanho do balão.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(20.dp))
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Como usar", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Abra uma página no leitor e toque no ícone de tradução na barra inferior " +
                            "(ou toque e segure na página e escolha Traduzir página). " +
                            "A página traduzida fica em cache e dá para alternar entre original e traduzida.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it; saved = false; FireonTranslatorPrefs.save(context, it, baseUrl, model) },
                label = { Text("Chave de API") },
                supportingText = { Text("Fica salva só neste aparelho") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = model,
                onValueChange = { model = it; saved = false; FireonTranslatorPrefs.save(context, apiKey, baseUrl, it) },
                label = { Text("Modelo de IA") },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it; saved = false; FireonTranslatorPrefs.save(context, apiKey, it, model) },
                label = { Text("Endereço base da API") },
                supportingText = { Text("Compatível com OpenAI. Idioma de destino: português") },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = {
                    FireonTranslatorPrefs.save(context, apiKey, baseUrl, model)
                    saved = true
                    Toast.makeText(
                        context,
                        if (apiKey.isBlank()) "Chave vazia: cole a chave antes de traduzir" else "Chave salva",
                        Toast.LENGTH_LONG,
                    ).show()
                },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("Salvar") }
            if (saved) {
                Spacer(Modifier.height(12.dp))
                Text(
                    "Salvo. Já pode traduzir uma página no leitor.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}
