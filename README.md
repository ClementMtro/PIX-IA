# 🚀 LiteRT API Server

> **⚠️ Disclaimer (Vibe Coder Edition):**  
> Ce projet n'a pas la prétention d'être "pro" ou prêt pour une production d'entreprise ! C'est avant tout un projet "maison" (home project) créé par pure passion pour l'IA, codé "à la vibe" (vibe coder) pour s'amuser avec des LLMs en local sur Android. Si le code n'est pas académique, c'est normal, c'est fait avec le cœur ! ❤️

LiteRT API Server is a powerful Android-based server that exposes **Google's LiteRT (formerly TensorFlow Lite / MediaPipe)** as a high-performance, local REST API. 

Built in Kotlin with **Ktor**, this application turns any compatible Android device (Phone, Tablet, or TV Box) into an autonomous AI server running Large Language Models (LLMs) like Gemma entirely on-device (Edge AI).

---

## ✨ Features

- **🧠 Local LLM Inference:** Run `.tflite` / `.litertlm` models directly on the device using the CPU, GPU, or NPU.
- **🔌 LoRA Adapters Support:** Dynamically load and swap LoRA adapters to change the AI's behavior without reloading the massive base model.
- **🌐 REST API:** Exposes OpenAI-compatible `/v1/chat/completions` endpoints.
- **🛠️ Built-in Web Admin Panel:** Manage models, upload `.tflite` files directly from your browser, and monitor hardware metrics.
- **📊 Real-time Monitoring:** Tracks RAM usage and device temperature to prevent thermal throttling.
- **⚙️ Dynamic Parameters:** Supports modifying `temperature`, `topK`, `topP`, and system prompts per request.
- **🛡️ Secure Access:** API Key (Bearer Token) support to secure your endpoints.

---

## 📸 Web Administration Panel

The server runs a local web interface accessible via browser on your network (e.g., `http://<ANDROID_IP>:8080/admin`).
From the dashboard, you can:
1. Upload Base Models (`.tflite`).
2. Upload LoRA Adapters.
3. Manage active inferences.
4. Restart the background service.

---

## 🛠️ Tech Stack

- **Language:** Kotlin
- **Server Framework:** Ktor (Embedded Server)
- **AI Engine:** Google LiteRT (MediaPipe / TFLite)
- **Frontend (Admin Panel):** Vanilla HTML/CSS/JS with a dark mode glassmorphism UI.

---

## 🚀 Getting Started

### Prerequisites
- Android Studio.
- An Android device running Android 10+ (a powerful GPU is recommended for LLM inference).
- Pre-converted `.tflite` or `.litertlm` models (e.g., Gemma 2B converted for LiteRT).

### Installation
1. Clone this repository.
2. Open the project in **Android Studio**.
3. Build and install the APK on your device.
4. Launch the app and grant the necessary permissions (Storage & Network).
5. The server will start automatically on port `3000`.

---

## 📖 API Usage Example

You can query the server locally using standard `curl` or any OpenAI-compatible client.

```bash
curl -X POST http://<ANDROID_IP>:3000/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer YOUR_API_KEY" \
  -d '{
    "messages": [
      {"role": "system", "content": "You are a helpful assistant."},
      {"role": "user", "content": "Hello!"}
    ],
    "temperature": 0.7,
    "topK": 40
  }'
```

---

## 📜 License
This project is licensed under the MIT License.
