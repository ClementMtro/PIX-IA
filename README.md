# 🚀 LiteRT API Server

> **⚠️ Disclaimer (Vibe Coder Edition):**  
> This project does not claim to be "professional" or ready for enterprise production! It is above all a "home project" created out of pure passion for AI, coded "on the vibe" (vibe coder) to have fun with local LLMs on Android. If the code isn't perfectly academic, that's normal—it's made with love! ❤️

> **Note:** This API server is primarily developed, tested, and optimized for the **Gemma** model family (Gemma 2B, 4B, etc.) in `.litertlm` or `.tflite` format. While other models may theoretically load, the internal prompt formatting and memory management are specifically tailored for Gemma. The chat template embedded in the model file is applied automatically.

LiteRT API Server is a powerful Android-based server that exposes **Google's LiteRT (formerly TensorFlow Lite / MediaPipe)** as a high-performance, local REST API. 

Built in Kotlin with **Ktor**, this application turns any compatible Android device (Phone, Tablet, or TV Box) into an autonomous AI server running Large Language Models (LLMs) like Gemma entirely on-device (Edge AI).

---

## ✨ Features

- **🧠 Local LLM Inference:** Run `.tflite` / `.litertlm` models directly on the device using the CPU, GPU, or NPU.
- **🌐 REST API:** Exposes OpenAI-compatible `/v1/chat/completions` endpoints.
- **💬 Built-in Chat:** Talk to the model from the app or a browser, with images for models that accept them.
- **🔧 Tool Calling:** OpenAI-style `tools`, for models that support function calling.
- **🛠️ Built-in Web Admin Panel:** Manage models, upload `.tflite` files directly from your browser, and monitor hardware metrics.
- **📊 Real-time Monitoring:** Tracks RAM usage and device temperature to prevent thermal throttling.
- **⚙️ Dynamic Parameters:** Supports modifying `temperature`, `top_k`, `top_p`, `max_tokens`, and system prompts per request.
- **🛡️ Secure Access:** API Key (Bearer Token) support to secure your endpoints.

---

## 📸 Web Administration Panel

The server runs a local web interface accessible via browser on your network (e.g., `http://<ANDROID_IP>:3000/admin`).
To open it from another device, first set an admin password in the app, then log in with any user name. From the dashboard, you can:
1. Upload Base Models (`.tflite`).
2. Manage active inferences.
3. Restart the background service.
4. Chat with the loaded model.

---

## 🛠️ Tech Stack

- **Language:** Kotlin
- **Server Framework:** Ktor (Embedded Server)
- **AI Engine:** Google LiteRT (MediaPipe / TFLite)
- **Frontend (Admin Panel):** Vanilla HTML/CSS/JS with a dark mode glassmorphism UI.

---

## 🚀 Getting Started

### Prerequisites
- An arm64 Android device running Android 8+ (a powerful GPU is recommended for LLM inference).
- Pre-converted `.tflite` or `.litertlm` models (e.g., Gemma 2B converted for LiteRT).

### Installation
1. On your phone, download [pix-ia.apk](https://github.com/ClementMtro/PIX-IA/releases/latest/download/pix-ia.apk) (latest release).
2. Open it and allow your browser to install apps.
3. Launch the app and allow notifications.
4. The server will start automatically on port `3000`.

### Building
APKs are built by GitHub Actions on every pull request. Each push to `main` also publishes a release with the APK attached. They are signed with the key in the `KEYSTORE_BASE64` and `KEYSTORE_PASSWORD` repository secrets; without them each build gets a throwaway key and cannot update a previous install. To build locally instead, run `./gradlew assembleRelease` (JDK 25).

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
    "top_k": 40
  }'
```

`model` is optional: without it, the currently loaded model answers. The last message must come from the user or a tool. `content` can be a string or a list of `text` and `image_url` parts; images must be base64 data URLs, and image support must be enabled in the settings.

---

## 🔒 Security Notice

This application is designed as a **Homelab / Hobby project** to be run on a trusted local network. 

**Important:** The Web Administration Panel (`/admin`) only opens from the app itself until you set an admin password. The API (`/v1`) is open to your whole network until you set an API key. Traffic is plain HTTP: anyone able to spy on the network can read both. 

If you plan to expose this API Server to the public internet or an untrusted network, **DO NOT** expose port `3000` directly. It is highly recommended to place the application behind a secure reverse proxy (like **Nginx**, **Caddy**, or **Traefik**) and configure SSL/TLS.

---

## 📜 License
This project is licensed under the [MIT License](LICENSE).

---
*Made with ❤️ by Clement Monteiro*
