package main

import (
	"crypto/tls"
	"crypto/x509"
	"flag"
	"log"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"strings"
	"time"
)

func main() {
	listen := flag.String("listen", "127.0.0.1:18080", "listen address")
	target := flag.String("target", "https://node.tailcbb149.ts.net:9443", "TT01 origin URL")
	caFile := flag.String("ca", "", "additional CA bundle (PEM) for the origin")
	flag.Parse()

	origin, err := url.Parse(*target)
	if err != nil {
		log.Fatal(err)
	}

	transport := &http.Transport{
		MaxIdleConns:          16,
		MaxIdleConnsPerHost:   8,
		IdleConnTimeout:       90 * time.Second,
		ResponseHeaderTimeout: 120 * time.Second,
		DisableCompression:    true,
		// TT01 answers with "Connection: close". Disabling keep-alives avoids
		// speculative extra TLS connections that the origin would abort.
		DisableKeepAlives: true,
	}
	if strings.EqualFold(origin.Scheme, "https") {
		pool, err := x509.SystemCertPool()
		if err != nil || pool == nil {
			pool = x509.NewCertPool()
		}
		if *caFile != "" {
			pem, err := os.ReadFile(*caFile)
			if err != nil {
				log.Fatalf("CA read failed: %v", err)
			}
			if !pool.AppendCertsFromPEM(pem) {
				log.Fatalf("CA parse failed: %s", *caFile)
			}
		}
		transport.TLSClientConfig = &tls.Config{
			MinVersion: tls.VersionTLS12,
			RootCAs:    pool,
		}
	}

	proxy := httputil.NewSingleHostReverseProxy(origin)
	proxy.FlushInterval = -1
	proxy.Transport = transport
	director := proxy.Director
	proxy.Director = func(req *http.Request) {
		director(req)
		req.Header.Set("X-Forwarded-Proto", "https")
		req.Header.Set("X-Forwarded-Host", req.Host)
		if host := req.Header.Get("X-Forwarded-For"); host != "" {
			req.Header.Set("X-Forwarded-For", host+", "+req.RemoteAddr)
		} else {
			req.Header.Set("X-Forwarded-For", req.RemoteAddr)
		}
	}

	server := &http.Server{
		Addr:              *listen,
		Handler:           proxy,
		ReadHeaderTimeout: 15 * time.Second,
	}
	log.Printf("ZD1 proxy %s -> %s (ca=%s)", *listen, *target, *caFile)
	log.Fatal(server.ListenAndServe())
}
