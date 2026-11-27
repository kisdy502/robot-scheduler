FROM sz-jfrog.zioneer.com/zioneer-docker-dev-virtual/qcrobot/base-images/flyway-pg-11.0-alpine:20260526-1d25be2

# 拷贝SQL
COPY src/main/resources/db/migration/ /flyway/sql/
# 运行脚本
COPY run-flyway.sh /usr/local/bin/

USER root
RUN chmod +x /usr/local/bin/run-flyway.sh
USER flyway

ENTRYPOINT ["/usr/local/bin/run-flyway.sh"]
