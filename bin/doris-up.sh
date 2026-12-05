#!/usr/bin/env bash
# 起一个单机 Doris 集群，供差分测试用。
#
# 这个脚本里的每个参数都是踩出来的。Doris 的 BE 会做三项宿主机检查，
# 任何一项不过就直接退出，而报错信息出现在容器日志的**后半段**，
# 前半段全是正常的注册流程——很容易以为它起来。
#
#   1. vm.max_map_count >= 2000000
#   2. 不能有 swap
#   3. nofile >= 655350
#
# 前两项在 macOS 上没法直接改（没有 vm.max_map_count 这个 oid），
# 但 --privileged 容器里可以改，而且只影响容器，不动宿主机。
set -euo pipefail

FE_IMAGE=${FE_IMAGE:-apache/doris:fe-2.1.7}
BE_IMAGE=${BE_IMAGE:-apache/doris:be-2.1.7}
DB=${DB:-cairn_test}

docker rm -f doris-fe doris-be >/dev/null 2>&1 || true
docker network rm doris-net >/dev/null 2>&1 || true
docker network create --subnet 172.20.80.0/24 doris-net >/dev/null

echo "启动 FE…"
docker run -d --name doris-fe --network doris-net --ip 172.20.80.2 \
  -p 9030:9030 -p 8030:8030 \
  -e FE_SERVERS="fe1:172.20.80.2:9010" -e FE_ID=1 \
  "$FE_IMAGE" >/dev/null

# 等 FE 能响应再起 BE。BE 的入口脚本会轮询 FE，但让 FE 先就绪能少绕一圈。
for i in $(seq 1 40); do
  if docker exec doris-fe mysql -h127.0.0.1 -P9030 -uroot -e 'select 1' >/dev/null 2>&1; then
    break
  fi
  sleep 2
done

echo "启动 BE（特权模式：需要改容器的 vm.max_map_count 与 swap）…"
docker run -d --name doris-be --network doris-net --ip 172.20.80.3 --privileged \
  --ulimit nofile=655350:655350 \
  -e FE_SERVERS="fe1:172.20.80.2:9010" -e BE_ADDR="172.20.80.3:9050" \
  --entrypoint bash "$BE_IMAGE" -c '
    sysctl -w vm.max_map_count=2000000 >/dev/null 2>&1
    swapoff -a >/dev/null 2>&1
    ulimit -n 655350 2>/dev/null
    exec bash entry_point.sh
  ' >/dev/null

# 等 BE 心跳。
#
# 不要按列号解析 show backends —— 列的位置随版本变，而"错一位"
# 的表现是「脚本说没就绪，其实早就好了」。这里用**真的建表**来判断：
# 表能建出来，就说明 BE 在服务。
echo "等 BE 心跳…"
for i in $(seq 1 60); do
  if docker exec doris-fe mysql -h127.0.0.1 -P9030 -uroot \
      -e "CREATE DATABASE IF NOT EXISTS $DB; USE $DB; CREATE TABLE IF NOT EXISTS cairn_probe (k INT) DISTRIBUTED BY HASH(k) BUCKETS 1 PROPERTIES ('replication_num'='1')" >/dev/null 2>&1; then
    docker exec doris-fe mysql -h127.0.0.1 -P9030 -uroot -e "USE $DB; DROP TABLE IF EXISTS cairn_probe" >/dev/null 2>&1 || true
    echo "BE 已就绪"
    echo
    echo "Doris 可用：jdbc:mysql://127.0.0.1:9030/$DB  (root, 无密码)"
    exit 0
  fi
  sleep 3
done

echo "BE 未在 3 分钟内就绪。排查：" >&2
echo "  rtk proxy docker logs doris-be | tail -40" >&2
echo "常见原因：vm.max_map_count 未生效、swap 未关、nofile 不足 —— 见脚本头部说明。" >&2
exit 1
