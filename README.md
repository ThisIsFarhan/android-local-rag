# Offline RAG on Android with llama.cpp and BM25

An Android app that answers questions about a small set of documents, running entirely on the phone. It uses **Qwen3 0.6B (8-bit GGUF)** as the language model and **BM25** keyword search to find the relevant text. No server, embedding model or vector database is needed.

It is built on the [`examples/llama.android`](https://github.com/ggml-org/llama.cpp/tree/master/examples/llama.android) demo from llama.cpp.

## How it works

1. You type a question.
2. BM25 searches the documents and picks up to 3 matching chunks.
3. The app puts those chunks and your question into one prompt.
4. The model writes an answer on the phone.
5. The app shows the answer, the chunks it used and performance numbers.

This pattern is called **RAG** (retrieval-augmented generation): look things up first, then answer.

## What the original demo does

It lets you pick a GGUF model file, then chat with it. It has no document search, keeps the chat history between messages and shows no speed numbers on screen.

## What was changed

### 1. Added document search (`Bm25.kt`, new)

BM25 scores each chunk by how well its words match the question. Rare words count for more than common ones, and long chunks are adjusted so they don't win just by being long.

Two small additions improve the matching:

- **Stopword removal:** words such as "the", "so" and "why" are ignored. Before this, a filler word could make the wrong chunk rank first.
- **Light stemming:** word endings are trimmed, so "drain" matches "draining".

### 2. Added a knowledge base (`assets/corpus.txt`, new)

A short story about repairing a remote weather station, split into 7 chunks. Each paragraph is one chunk, separated by a blank line. Replace this file to ask about your own text.

### 3. Added a way to clear chat history (engine code)

The demo remembers earlier messages. We confirmed this by giving the model a secret code and asking for it in the next message: it remembered. For RAG this is a problem, because chunks from an old question can affect a new answer.

We added a `resetChat()` function in three files of the `lib` module:

| File | Change |
|---|---|
| `ai_chat.cpp` | New C++ function that clears the chat messages, position and model memory (KV cache) |
| `InferenceEngine.kt` | Declares `resetChat()` |
| `InferenceEngineImpl.kt` | Connects Kotlin to the C++ function |

The app calls it before every question. After the change, the model no longer remembered the code.

### 4. Rewrote the main screen logic (`MainActivity.kt`)

- Each question now goes through search, prompt building, history reset and generation.
- If no chunk matches, the app says so without calling the model.
- The saved model copy uses the real file name. The demo named it from the file's metadata, so two versions of one model could be mixed up.
- A model is copied to a temporary file first, so a half-copied file is never loaded.
- Errors are shown on screen, and buttons are re-enabled if generation is interrupted.
- Replies are limited in length.
- `/no_think` is added to prompts to turn off Qwen3's thinking mode, and empty `<think>` tags are hidden.
- The metadata dump and the unused benchmark function were removed.

### 5. New look (`activity_main.xml`, `themes.xml`, message bubbles)

- A title, a line showing the model name, size and load time, and a switch to turn retrieval on or off.
- A fixed light theme, so the phone's dark mode does not change the app.

`MessageAdapter.kt` is unchanged.

## The prompt

With retrieval **on**:

```
Answer using only the context. If the answer is not there, say you don't know.

Context:
<retrieved chunks>

Question: <your question> /no_think
```

With retrieval **off**:

```
<your question> /no_think
```

## Metrics shown with each reply

| Metric | Meaning |
|---|---|
| Retrieval | Time taken by BM25 |
| TTFT | Time to first token |
| Decode | Tokens per second while writing the answer |
| Output | Number of tokens and time spent writing |
| Total | Search plus generation |
| Prompt | Length of the prompt in characters |
| App RAM | Memory used after the reply (not the peak) |
| Battery | Battery temperature |

Token counts are approximate, because the app counts the pieces of text as they arrive.

## Retrieval test

| Question | Correct chunk | Rank |
|---|---|---|
| Why did the battery drain so fast? | 4 | 1st |
| Ridge Seven barometric pressure | 0 | 1st |
| What caused the water damage inside the box? | 3 | 3rd |
| How did Tariq prevent it from happening again? | 5 | 3rd (tied) |

The correct chunk was in the top 3 for all four questions, and first for two.

## Known limitations

- BM25 matches words, not meaning. It cannot connect "water" with "condensation".
- The stemming is very simple and made for English.
- A 0.6B model can give wrong answers even when the right text is retrieved.
- The documents are built into the app.

## Screenshots

**Retrieval on:** *Why did the battery drain so fast?*

<img src="screenshots/test_1.jpeg" alt="Battery question with BM25 on" width="300">

**Retrieval off:** the same question without the documents.

<img src="screenshots/test_2.jpeg" alt="Battery question with BM25 off" width="300">

**A harder question:** *What caused the water damage inside the box?*

<img src="screenshots/test_3.jpeg" alt="Water damage question with BM25 on" width="300">

The performance numbers for each run are shown under the answer.

## What we observed

- **Water damage question:** BM25 ranked the correct chunk only third, but the model still answered correctly, because all top 3 chunks go into the prompt.
- **Unanswerable question:** "How much did the repair cost?" matched no chunk, so the app said so without calling the model. A question that shares words with the documents would still reach the model.

## Test setup

| Item | Value |
|---|---|
| Model | Qwen3 0.6B, Q8_0 GGUF |
| Build | Debug app, native C++ compiled as Release |

## Build and run

Requirements: Android Studio, a phone with Android 13 or newer, NDK 29.0.13113456, CMake, and JDK 17 and 21.

```bash
git clone --recurse-submodules https://github.com/ThisIsFarhan/android-local-rag.git
```

1. Open the `android` folder in Android Studio.
2. Set **Gradle JDK** to 21.
3. Connect your phone and press **Run**.
4. Download a Qwen3 0.6B Q8 GGUF from [Qwen/Qwen3-0.6B-GGUF](https://huggingface.co/Qwen/Qwen3-0.6B-GGUF) to the phone.
5. Pick the file in the app and ask a question.

## Credits

Built on [llama.cpp](https://github.com/ggml-org/llama.cpp) (MIT licence). Developed with help from AI tools.
