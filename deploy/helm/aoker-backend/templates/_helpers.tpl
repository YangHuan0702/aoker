{{- define "aoker.name" -}}
{{- .Release.Name | trunc 45 | trimSuffix "-" -}}
{{- end -}}

{{- define "aoker.labels" -}}
app.kubernetes.io/name: aoker-backend
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{- define "aoker.serviceName" -}}
{{- $service := index .root.Values.services .component -}}
{{- $service.serviceName | default (printf "%s-%s" (include "aoker.name" .root) .component) -}}
{{- end -}}

{{- define "aoker.url" -}}
{{- $service := index .root.Values.services .component -}}
http://{{ include "aoker.serviceName" . }}:{{ $service.service.port }}
{{- end -}}

{{- define "aoker.image" -}}
{{- $image := .service.image -}}
{{- $tag := $image.tag | default .root.Values.global.imageTag -}}
{{- $registry := .root.Values.global.imageRegistry | trimSuffix "/" -}}
{{- if $registry -}}
{{ printf "%s/%s:%s" $registry $image.repository $tag }}
{{- else -}}
{{ printf "%s:%s" $image.repository $tag }}
{{- end -}}
{{- end -}}

{{- define "aoker.deployServiceAccount" -}}
{{- .Values.deployServer.serviceAccount.name | default (printf "%s-deploy-server" (include "aoker.name" .)) -}}
{{- end -}}
