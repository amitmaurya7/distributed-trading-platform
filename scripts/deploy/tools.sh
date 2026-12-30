#!/bin/sh
# Verified Linux amd64 tools, installed only into the requested new directory.
set -eu
mkdir "$1"
cd "$1"
fetch() {
    curl --fail --silent --show-error --location --retry 3 --max-time 180 "$1" -o "$2"
    echo "$3  $2" | sha256sum -c -
}
fetch https://dl.k8s.io/release/v1.34.3/bin/linux/amd64/kubectl kubectl ab60ca5f0fd60c1eb81b52909e67060e3ba0bd27e55a8ac147cbc2172ff14212
fetch https://github.com/kubernetes-sigs/kind/releases/download/v0.30.0/kind-linux-amd64 kind 517ab7fc89ddeed5fa65abf71530d90648d9638ef0c4cde22c2c11f8097b8889
fetch https://github.com/yannh/kubeconform/releases/download/v0.7.0/kubeconform-linux-amd64.tar.gz schema.tgz c31518ddd122663b3f3aa874cfe8178cb0988de944f29c74a0b9260920d115d3
fetch https://github.com/aquasecurity/trivy/releases/download/v0.69.3/trivy_0.69.3_Linux-64bit.tar.gz scanner.tgz 1816b632dfe529869c740c0913e36bd1629cb7688bd5634f4a858c1d57c88b75
tar xzf schema.tgz kubeconform
tar xzf scanner.tgz trivy
chmod 755 kind kubectl
