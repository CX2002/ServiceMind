#!/bin/sh
set -eu

repository=https://huggingface.co/BAAI/bge-reranker-base/resolve/2cfc18c9415c912f9d8155881c133215df768a70
directory=/data/bge-reranker-base
mkdir -p "$directory"
for file in config.json tokenizer.json tokenizer_config.json special_tokens_map.json; do
  if [ ! -s "$directory/$file" ]; then
    curl --fail --show-error --silent --location --retry 3 --connect-timeout 15 \
      --output "$directory/$file.part" "$repository/$file"
    mv "$directory/$file.part" "$directory/$file"
  fi
done

weights="$directory/model.safetensors"
partial="$weights.part"
if [ ! -s "$weights" ]; then
  if [ ! -f "$partial" ] || [ "$(wc -c < "$partial")" -ne 1112206140 ]; then
    curl --fail --show-error --silent --location --retry 3 --connect-timeout 15 \
      --continue-at - --output "$partial" "$repository/model.safetensors"
  fi
  if ! printf '%s  %s\n' ced967c45fd1902eb92716c9ceeca7c95a936770ea9db611f5a841b926e33fbd "$partial" | sha256sum -c -; then
    rm -f "$partial"
    exit 1
  fi
  mv "$partial" "$weights"
fi
