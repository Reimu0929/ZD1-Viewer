package main

import (
	"fmt"
	"os"
	"path/filepath"
)

func crc32mpeg(data []byte) uint32 {
	crc := uint32(0xFFFFFFFF)
	for _, b := range data {
		crc ^= uint32(b) << 24
		for i := 0; i < 8; i++ {
			if crc&0x80000000 != 0 {
				crc = (crc << 1) ^ 0x04C11DB7
			} else {
				crc <<= 1
			}
		}
	}
	return crc
}

func putCRC(section []byte) {
	crc := crc32mpeg(section[:len(section)-4])
	n := len(section)
	section[n-4] = byte(crc >> 24)
	section[n-3] = byte(crc >> 16)
	section[n-2] = byte(crc >> 8)
	section[n-1] = byte(crc)
}

// section returns the payload section of a PUSI TS packet (nil if absent).
func section(p []byte) []byte {
	if p[0] != 0x47 || len(p) < 188 {
		return nil
	}
	if p[1]&0x40 == 0 {
		return nil
	}
	afc := (p[3] >> 4) & 3
	pos := 4
	if afc&2 != 0 {
		if pos >= 188 {
			return nil
		}
		pos += 1 + int(p[pos])
	}
	if afc&1 == 0 || pos >= 188 {
		return nil
	}
	pos += 1 + int(p[pos])
	if pos+3 > 188 {
		return nil
	}
	total := 3 + (int(p[pos+1]&0x0F)<<8 | int(p[pos+2]))
	if total > 188-pos {
		return nil
	}
	return p[pos : pos+total]
}

func pid(p []byte) int {
	return int(p[1]&0x1F)<<8 | int(p[2])
}

func fixFile(path string) error {
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	pmtPID := -1
	for off := 0; off+188 <= len(data); off += 188 {
		p := data[off : off+188]
		if pid(p) != 0 {
			continue
		}
		s := section(p)
		if s == nil || s[0] != 0x00 || len(s) < 12 {
			continue
		}
		for i := 8; i+4 <= len(s)-4; i += 4 {
			pn := int(s[i])<<8 | int(s[i+1])
			if pn == 0 {
				continue
			}
			pmtPID = int(s[i+2]&0x1F)<<8 | int(s[i+3])
			break
		}
		if pmtPID >= 0 {
			break
		}
	}
	if pmtPID < 0 {
		return fmt.Errorf("no PAT/PMT in %s", path)
	}
	patCount, pmtCount := 0, 0
	for off := 0; off+188 <= len(data); off += 188 {
		p := data[off : off+188]
		pid := pid(p)
		if pid != 0 && pid != pmtPID {
			continue
		}
		s := section(p)
		if s == nil {
			continue
		}
		if pid == 0 && s[0] == 0x00 && len(s) >= 12 {
			for i := 8; i+4 <= len(s)-4; i += 4 {
				pn := int(s[i])<<8 | int(s[i+1])
				if pn == 0 {
					continue
				}
				s[i] = 0
				s[i+1] = 1
				putCRC(s)
				patCount++
				break
			}
		} else if pid == pmtPID && s[0] == 0x02 && len(s) >= 12 {
			s[3] = 0
			s[4] = 1
			putCRC(s)
			pmtCount++
		}
	}
	if err := os.WriteFile(path, data, 0600); err != nil {
		return err
	}
	fmt.Printf("%s pmt=%d pat=%d pmt_sections=%d\n", filepath.Base(path), pmtPID, patCount, pmtCount)
	return nil
}

func main() {
	if len(os.Args) < 2 {
		fmt.Println("usage: tsfix <dir>")
		os.Exit(2)
	}
	files, err := filepath.Glob(filepath.Join(os.Args[1], "chunk_*.ts"))
	if err != nil || len(files) == 0 {
		fmt.Println("no chunk files")
		os.Exit(1)
	}
	for _, f := range files {
		if err := fixFile(f); err != nil {
			fmt.Println("ERR", f, err)
			os.Exit(1)
		}
	}
}
