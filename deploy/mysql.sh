#!/bin/bash
set -eu
mkdir -p /run/mysqld /var/lib/mysql
chown 65534:65534 /run/mysqld /var/lib/mysql
params=(--user=nobody --datadir=/var/lib/mysql --socket=/run/mysqld/mysqld.sock --pid-file=/run/mysqld/mysql.pid --secure-file-priv=NULL --performance-schema=OFF --innodb-buffer-pool-size=96M --max-connections=48 --mysqlx=OFF)
if [[ ! -d /var/lib/mysql/mysql ]]; then
    mysqld "${params[@]}" --initialize-insecure
fi
if [[ ! -e /var/lib/mysql/.ready ]]; then
    mysqld "${params[@]}" --skip-networking --daemonize
    mysql --socket=/run/mysqld/mysqld.sock -u root < /docker-entrypoint-initdb.d/setup.sql
    mysql --socket=/run/mysqld/mysqld.sock -u root -e "ALTER USER root@localhost IDENTIFIED BY RANDOM PASSWORD; SHUTDOWN" >/dev/null
    while [[ -e /run/mysqld/mysql.pid ]]; do sleep .2; done
    touch /var/lib/mysql/.ready
fi
exec mysqld "${params[@]}" --bind-address=0.0.0.0
