{{/* 资源名：<release>-<组件>，Release 名就是 zhiwei 时不重复 */}}
{{- define "zhiwei.fullname" -}}
{{- if eq .Release.Name "zhiwei" -}}zhiwei{{- else -}}{{ .Release.Name }}-zhiwei{{- end -}}
{{- end -}}

{{- define "zhiwei.name" -}}
{{ include "zhiwei.fullname" .root }}-{{ .component }}
{{- end -}}

{{- define "zhiwei.labels" -}}
app.kubernetes.io/name: zhiwei
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/component: {{ .component }}
app.kubernetes.io/version: {{ .root.Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
helm.sh/chart: {{ .root.Chart.Name }}-{{ .root.Chart.Version }}
{{- end -}}

{{- define "zhiwei.selector" -}}
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/component: {{ .component }}
{{- end -}}

{{/* 应用镜像：<registry>/<name>:<tag> */}}
{{- define "zhiwei.image" -}}
{{ .root.Values.global.imageRegistry }}/{{ .name }}:{{ .root.Values.global.imageTag | default .root.Chart.AppVersion }}
{{- end -}}

{{- define "zhiwei.secretName" -}}
{{ .Values.secrets.existingSecret | default (printf "%s-secrets" (include "zhiwei.fullname" .)) }}
{{- end -}}

{{/* 中间件地址：内置时用集群内 Service 名，否则用 external 配置 */}}
{{- define "zhiwei.mysqlHost" -}}
{{ if .Values.infra.mysql.enabled }}{{ include "zhiwei.fullname" . }}-mysql{{ else }}{{ required "infra.mysql.enabled=false 时必须设置 external.mysql.host" .Values.external.mysql.host }}{{ end }}
{{- end -}}
{{- define "zhiwei.mysqlPort" -}}
{{ if .Values.infra.mysql.enabled }}3306{{ else }}{{ .Values.external.mysql.port }}{{ end }}
{{- end -}}
{{- define "zhiwei.redisHost" -}}
{{ if .Values.infra.redis.enabled }}{{ include "zhiwei.fullname" . }}-redis{{ else }}{{ required "external.redis.host" .Values.external.redis.host }}{{ end }}
{{- end -}}
{{- define "zhiwei.redisPort" -}}
{{ if .Values.infra.redis.enabled }}6379{{ else }}{{ .Values.external.redis.port }}{{ end }}
{{- end -}}
{{- define "zhiwei.rabbitHost" -}}
{{ if .Values.infra.rabbitmq.enabled }}{{ include "zhiwei.fullname" . }}-rabbitmq{{ else }}{{ required "external.rabbitmq.host" .Values.external.rabbitmq.host }}{{ end }}
{{- end -}}
{{- define "zhiwei.rabbitPort" -}}
{{ if .Values.infra.rabbitmq.enabled }}5672{{ else }}{{ .Values.external.rabbitmq.port }}{{ end }}
{{- end -}}
{{- define "zhiwei.esUrl" -}}
{{ if .Values.infra.elasticsearch.enabled }}http://{{ include "zhiwei.fullname" . }}-elasticsearch:9200{{ else }}{{ required "external.elasticsearchUrl" .Values.external.elasticsearchUrl }}{{ end }}
{{- end -}}
{{- define "zhiwei.minioEndpoint" -}}
{{ if .Values.infra.minio.enabled }}http://{{ include "zhiwei.fullname" . }}-minio:9000{{ else }}{{ required "external.minioEndpoint" .Values.external.minioEndpoint }}{{ end }}
{{- end -}}
{{/* Nginx 反代对象存储的上游：内置 MinIO 用完整域名（原因见 apps.yaml 里 Web 的环境变量），外部 S3 去掉协议头 */}}
{{- define "zhiwei.minioUpstream" -}}
{{ if .Values.infra.minio.enabled }}{{ include "zhiwei.fullname" . }}-minio.{{ .Release.Namespace }}.svc.{{ .Values.global.clusterDomain }}:9000{{ else }}{{ .Values.external.minioEndpoint | trimPrefix "http://" | trimPrefix "https://" }}{{ end }}
{{- end -}}

{{- define "zhiwei.milvusUri" -}}
{{ if .Values.infra.milvus.enabled }}http://{{ include "zhiwei.fullname" . }}-milvus:19530{{ else }}{{ required "external.milvusUri" .Values.external.milvusUri }}{{ end }}
{{- end -}}
{{- define "zhiwei.nacosAddr" -}}
{{ if .Values.infra.nacos.enabled }}{{ include "zhiwei.fullname" . }}-nacos:8848{{ else }}{{ required "external.nacosAddr" .Values.external.nacosAddr }}{{ end }}
{{- end -}}

{{/* 从 Secret 取值的环境变量 */}}
{{- define "zhiwei.secretEnv" -}}
- name: {{ .env }}
  valueFrom:
    secretKeyRef:
      name: {{ include "zhiwei.secretName" .root }}
      key: {{ .key }}
{{- end -}}

{{/* 等待依赖就绪的 initContainer：TCP 能连上即可（各中间件的 Service 只在 Pod Ready 后才有 Endpoint） */}}
{{- /* 等 Nacos 里本环境的配置导入完成（nacos-init Job）：Java 服务缺配置会直接启动失败，先等再启动 */ -}}
{{- define "zhiwei.waitForNacosConfig" -}}
- name: wait-for-nacos-config
  image: busybox:1.36
  imagePullPolicy: IfNotPresent
  command:
    - sh
    - -c
    - |
      url="http://{{ include "zhiwei.nacosAddr" .root }}/nacos/v1/cs/configs?dataId=zhiwei-common.yaml&group=DEFAULT_GROUP&tenant={{ .root.Values.nacos.namespace }}"
      until wget -q -O /dev/null "$url"; do echo "waiting for nacos config {{ .root.Values.nacos.namespace }}/zhiwei-common.yaml"; sleep 3; done
{{- end -}}

{{- define "zhiwei.waitFor" -}}
- name: wait-for-deps
  image: busybox:1.36
  imagePullPolicy: IfNotPresent
  command:
    - sh
    - -c
    - |
      for target in {{ join " " .targets }}; do
        host=${target%:*}; port=${target#*:}
        until nc -z -w 2 "$host" "$port"; do echo "waiting for $target"; sleep 3; done
      done
{{- end -}}
