package com.gongsi.collect.job;

import org.springframework.batch.core.Job;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.launch.support.RunIdIncrementer;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 지난 날짜의 변동 감지만 다시 돌리는 수동 Job (원문은 다시 받지 않는다) */
@Configuration
public class DiffReplayJobConfig {

    public static final String JOB_NAME = "diffReplayJob";

    // run.id 를 올려 같은 targetDate 를 여러 번 돌릴 수 있다
    @Bean
    public Job diffReplayJob(JobRepository jobRepository, Step diffStep) {
        return new JobBuilder(JOB_NAME, jobRepository)
                .incrementer(new RunIdIncrementer())
                .start(diffStep)
                .build();
    }
}
