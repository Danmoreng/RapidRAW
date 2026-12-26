# EmbeddingGemma 2 precision comparison

29 November 2026 · RapidRAW Compose `f76b3d5e` · Linux, Ryzen 9 9955HX3D and NVIDIA RTX 5080 Laptop GPU, driver 620.73.04 · ONNX Runtime 1.32.0 and native WebGPU 0.6.0

The application manifests pin the FP32 and FP16 text and vision graphs at `daa72c51243991dfcaf9f9137d2c573d8f7790c0`. Search embeddings have 768 float32 components and occupy 3,072 bytes per vector in the catalogue. The comparison used FP32, FP16, Q8, Q4 and Q4-FP16 exports of the same revision. All candidate graph and weight files matched the pinned sizes and SHA-256 hashes. [Published ONNX variants](https://huggingface.co/onnx-community/embeddinggemma-2-ONNX) · [FP32 manifest](native/src/semantic/embeddinggemma2-fp32.json) · [FP16 manifest](native/src/semantic/embeddinggemma2-fp16.json)

## Speed and size

| Variant | Installed assets | Photo median, WebGPU | Photo median, CPU | Query median, WebGPU | Query median, CPU | CPU peak RSS |
| ------- | ---------------: | -------------------: | ----------------: | -------------------: | ----------------: | -----------: |
| FP32    |         1,788 MB |             166.6 ms |        1,443.5 ms |               8.9 ms |           15.2 ms |    3,360 MiB |
| FP16    |           910 MB |             101.5 ms |        1,691.7 ms |               9.3 ms |           17.0 ms |    3,813 MiB |
| Q8      |           542 MB |             186.7 ms |        1,512.4 ms |               7.4 ms |           40.8 ms |    2,631 MiB |
| Q4      |           316 MB |             179.7 ms |        1,519.6 ms |               7.2 ms |           12.2 ms |    2,444 MiB |
| Q4-FP16 |           287 MB |             105.9 ms |        1,881.3 ms |              13.1 ms |           13.2 ms |    2,712 MiB |

Asset sizes are decimal MB and include the approximately 32 MB of shared tokenizer and configuration files. The isolated test executable used RapidRAW's Rust/ORT inference, preprocessing and tokenizer. A fresh process loaded each of ten model/provider combinations, warmed one photo and one query, then embedded the same 60 photos and 32 German and English queries. Photo timings include decode, preprocessing and inference. Query timings cover tokenization and inference. CPU used four threads. Rankings use normalized vector dot products. SQLite latency and VRAM were outside this measurement.

The requested WebGPU provider stayed active on the NVIDIA device in all five runs. A separate one-photo and one-query trace confirmed WebGPU and CPU operator execution in both graphs for all variants. The FP32 and Q8 traces each recorded 4,128 WebGPU and 148 CPU events in the text graph and 1,354 WebGPU and 80 CPU events in the vision graph. FP16 and Q4-FP16 each recorded 4,160 and 148 in text and 1,374 and 80 in vision. Q4 matched the FP32 counts. Each trace includes a warm-up and a measured invocation of both inputs.

## Retrieval

The sample contains 48 COCO validation images, eight sample images and four Canon files including a CR3. Every model/provider combination returned a labeled relevant first result for 28 of 32 queries and a relevant result within the first five for all 32. All four Canon text queries returned a relevant first result. For WebGPU, mean average precision at ten was 0.8341 for FP32 and FP16, 0.8339 for Q8, and 0.8359 for both 4-bit variants. For image-to-image ranking it was 0.6673 for FP32, 0.6667 for FP16, 0.6616 for Q8, 0.6791 for Q4, and 0.6798 for Q4-FP16. The exact first result agreed with FP32 in 31 of 32 queries for FP16 and Q8, 29 for Q4, and 30 for Q4-FP16. The lowest photo-vector cosine versus FP32 was 0.99993 for FP16, 0.99650 for Q8, and approximately 0.974 for both 4-bit variants. This pilot supports a practical comparison of the options. Larger personal collections and other hardware still need their own validation.

FP16 was the fastest WebGPU option for photo ingestion on the tested RTX. Q8 gives a smaller download and used about 729 MiB less peak process RAM than FP32 on the CPU, where ingestion was about 5% slower. Q4 offers the smallest CPU peak process RAM of the tested variants. Q4-FP16 approaches FP16's WebGPU ingestion speed at about one third of the installed size.

RapidRAW now defaults to the FP16 export with 280 image tokens on the qualified RTX 5080 Laptop GPU via WebGPU, when the FP16 model files are available. FP32 remains the CPU default. The two exports share the existing catalogue index. The Windows follow-up on 20 Canon CR3s confirmed the same first result and relevant-result rank for all 21 queries in both cross-precision directions. A catalogue test continued indexing with FP16 and preserved the existing FP32 vector byte for byte. The legacy profile ID identifies this checkpoint and image pipeline on disk.

The PortableSSD archive `native-raw-studio/linux-verification-archive/embeddinggemma2-precision-2026-11-29` contains the cases, per-item measurements, checksummed weights, provider traces and scripts. The benchmark script can be included temporarily from the semantic test module and compiled with `cargo test --locked --offline --features calibration --lib --no-run`. The installed catalogue was outside the test path.
