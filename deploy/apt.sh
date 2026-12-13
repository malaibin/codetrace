set -eu
mkdir -p /etc/ssl/certs
cp /roots.pem /etc/ssl/certs/ca-certificates.crt
echo 'deb https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports noble main universe' >/etc/apt/sources.list
echo 'deb https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports noble-updates main universe' >>/etc/apt/sources.list
export DEBIAN_FRONTEND=noninteractive
mv /etc/apt/sources.list.d/ubuntu.sources /tmp/ubuntu.sources || true
apt-get -o Acquire::Languages=none update
apt-get install -y --no-install-recommends openjdk-21-jre-headless python3 mysql-server-core-8.0 mysql-client-core-8.0 libgomp1
cd /tmp
apt-get download prometheus
dpkg-deb -x prometheus*.deb /tmp/p
cp /tmp/p/usr/bin/prometheus /usr/local/bin/
prometheus --version
apt-get clean
